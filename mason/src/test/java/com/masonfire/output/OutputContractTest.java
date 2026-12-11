package com.masonfire.output;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.masonfire.TestFixtures;
import com.masonfire.config.ScenarioConfig;
import com.masonfire.fire.DefaultFireModel;
import com.masonfire.fire.DefaultSmokeModel;
import com.masonfire.fire.FireModel;
import com.masonfire.fire.SmokeModel;
import com.masonfire.grid.Grid2D;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** §7.2 / §7.4 / §7.6 / AC-05-01 / OUT-001 的输出契约测试。 */
class OutputContractTest {

    @TempDir
    Path tmp;

    private RunManifest fullManifest() {
        RunManifest m = new RunManifest();
        m.manifestId = "test-run-0001";
        m.projectVersion = "0.1.0-M1";
        m.gitCommit = "abcdef1234567890";
        m.masonVersion = "20";
        m.javaVersion = "17";
        m.os = "test-os";
        m.configHash = "abcdef";
        m.inputHash = "123456";
        m.seed = 7;
        m.spawnMode = "random";
        m.spawnSeed = 1713978519;
        m.agentModuleId = "m";
        m.agentModuleVersion = "0";
        m.simulationStatus = "timeout";
        m.terminationReason = "max_steps";
        m.startTime = "2026-11-11T22:00:00+08:00";
        m.endTime = "2026-11-11T22:00:01+08:00";
        m.exitCode = 0;
        return m;
    }

    @Test
    @DisplayName("AC-09-03 / OUT-001 完整 OutputSpec 通过冻结 Schema 校验")
    void validOutputSpecPasses() {
        RunWriter w = new RunWriter(tmp, "test-run-0001");
        ArrayNode traj = new ObjectMapper().createArrayNode();
        w.validate(w.buildOutputSpec(fullManifest(), traj));
    }

    @Test
    @DisplayName("AC-09-03 缺 runManifest 必填字段触发 OUT-001")
    void invalidOutputSpecRejected() {
        RunWriter w = new RunWriter(tmp, "test-run-0001");
        RunManifest m = fullManifest();
        m.gitCommit = null;
        ArrayNode traj = new ObjectMapper().createArrayNode();
        assertThrows(OutputException.class, () -> w.validate(w.buildOutputSpec(m, traj)));
    }

    @Test
    @DisplayName("TC-IT-004 / AC-05-01 离屏一帧：火焰/烟气像素均 >0 且 RGB 距离 ≥60")
    void offscreenPixelAssertion() throws Exception {
        Grid2D g = Grid2D.rectangle(5, 5);
        ScenarioConfig c = TestFixtures.config(5, 5, 0.0, "simplified-v1");
        c.fireSources.add(TestFixtures.fireSource(2, 2, 1000.0, 0.0));
        FireModel f = new DefaultFireModel(g, c);
        SmokeModel s = new DefaultSmokeModel(g, c, f);
        for (int step = 0; step < 10; step++) {
            f.step(step, step * 0.1);
            s.step(0.1);
        }
        FrameRenderer renderer = new FrameRenderer(g);
        FrameRenderer.FrameStats stats = renderer.render(
                new FrameRenderer.FieldInput(f.intensity(), s.isEnabled(), s.field(), 0.5f), 0.0);
        assertTrue(stats.firePixels > 0);
        assertTrue(stats.smokePixels > 0);
        assertTrue(stats.rgbDistance >= 60.0, "rgbDistance=" + stats.rgbDistance);
        assertTrue(stats.passesAc0501());
        renderer.writePng(tmp.resolve("frame.png"));
        assertTrue(Files.size(tmp.resolve("frame.png")) > 0);
    }

    @Test
    @DisplayName("AC-05-01 无火无烟时像素判据不成立（负例）")
    void pixelAssertionNegativeCase() {
        Grid2D g = Grid2D.rectangle(5, 5);
        ScenarioConfig c = TestFixtures.config(5, 5, 0.0, "none");
        FireModel f = new DefaultFireModel(g, c);
        SmokeModel s = new DefaultSmokeModel(g, c, f);
        FrameRenderer.FrameStats stats = new FrameRenderer(g).render(
                new FrameRenderer.FieldInput(f.intensity(), s.isEnabled(), s.field(), 0.5f), 0.0);
        assertEquals(0, stats.firePixels);
        assertEquals(0, stats.smokePixels);
        assertFalse(stats.passesAc0501());
    }

    @Test
    @DisplayName("§7.6 JSON Lines 日志必含字段、ERROR 全量、路径脱敏")
    void jsonLinesLogger() throws Exception {
        Path logDir = tmp.resolve("logs");
        JsonlLogger logger = new JsonlLogger(logDir, "run-1", 0.0); // INFO 全被采样掉
        logger.info("test", "info_event", "should be sampled out");
        logger.error("test", "error_event", "E:/secret/project/data/bim/a.ifc", "SIM-001");
        logger.close();

        List<String> lines = Files.readAllLines(logDir.resolve("run-run-1.jsonl"), StandardCharsets.UTF_8);
        assertEquals(1, lines.size(), "INFO sampled out, ERROR kept");
        JsonNode row = new ObjectMapper().readTree(lines.get(0));
        for (String key : new String[]{"timestamp", "level", "runId", "module", "event", "message", "errorCode"}) {
            assertTrue(row.has(key), "missing " + key);
        }
        assertEquals("ERROR", row.get("level").asText());
        assertEquals("SIM-001", row.get("errorCode").asText());
        assertTrue(row.get("message").asText().startsWith(".../bim/a.ifc"));
    }

    @Test
    @DisplayName("§7.6 路径脱敏：Windows / POSIX 绝对路径只保留最后两级")
    void pathMasking() {
        assertEquals(".../bim/a.ifc", JsonlLogger.sanitize("/home/user/data/bim/a.ifc"));
        assertEquals(".../bim/a.ifc", JsonlLogger.sanitize("E:\\secret\\data\\bim\\a.ifc"));
        assertEquals("relative/a.ifc", JsonlLogger.sanitize("relative/a.ifc"));
    }

    @Test
    @DisplayName("§7.4 TrajectoryWriter 写 header 与合法轨迹行")
    void trajectoryWriter() throws Exception {
        Path runDir = tmp.resolve("run");
        TrajectoryWriter tw = new TrajectoryWriter(runDir, "m1");
        tw.writeRow(3, 0.3, "agent-0000", new int[]{2, 3},
                new double[]{0.0, 1.0}, "moving", 12.5, 0);
        tw.close();
        assertEquals(1, tw.rowCount());
        assertTrue(Files.isRegularFile(runDir.resolve("trajectory.header.json")));
        List<String> lines = Files.readAllLines(runDir.resolve("trajectory.jsonl"), StandardCharsets.UTF_8);
        assertEquals(1, lines.size());
        JsonNode row = new ObjectMapper().readTree(lines.get(0));
        for (String key : new String[]{"manifestId", "step", "time", "agentId", "cell",
                "velocity", "state", "smokeExposure", "facing"}) {
            assertNotNull(row.get(key), "missing " + key);
        }
        assertEquals("agent-0000", row.get("agentId").asText());
        assertEquals(2, row.get("cell").size());
    }

    @Test
    @DisplayName("§7.2 manifest.json 可写且含 configHash / seed / spawnMode / simulationStatus")
    void manifestWrite() throws Exception {
        Path file = tmp.resolve("nested").resolve("manifest.json");
        fullManifest().write(file);
        JsonNode m = new ObjectMapper().readTree(Files.readAllBytes(file));
        assertTrue(m.has("configHash"));
        assertTrue(m.has("seed"));
        assertTrue(m.has("spawnMode"));
        assertTrue(m.has("simulationStatus"));
        assertEquals("grid2d", m.get("spatialModel").asText());
        assertEquals("deterministic-fixed-step", m.get("scheduler").asText());
        assertEquals(0.001, m.get("epsMetric").asDouble(), 1e-12);
    }
}
