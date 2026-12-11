package com.masonfire.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.masonfire.TestFixtures;
import com.masonfire.config.ConfigLoader;
import com.masonfire.config.ScenarioConfig;
import com.masonfire.output.RunManifest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * V1.1 出口通行语义的回归护栏（AC-M1-15）。
 *
 * <p>两条断言把两套语义钉死，任何一个方向被误改都会失败：
 *
 * <ul>
 *   <li>flow-rate（V1.1 默认）：撤离吞吐由比流量 × 出口宽度决定，agent 通过即离开、不占用出口 cell；</li>
 *   <li>capacity-gated（V1.0，显式关闭）：出口 cell 被终态 agent 永久占满，
 *       撤离人数上限 = 出口 cell 数 × 单 cell 容量（本场景 3 × 2 × 2 = <b>12</b>）。</li>
 * </ul>
 *
 * <p>12 这个数字同时是 V1.0 缺陷的量化证据：它由网格几何决定，与通行能力无关。
 */
class ExitFlowSemanticsTest {

    /** 场景几何：3 个出口 × 2 个 cell，behavior.cellCapacity=2 → V1.0 上限 12 人。 */
    private static final String SCENARIO = "m1-coordinated-open.json";
    private static final int CAPACITY_GATED_CAP = 12;

    @TempDir
    Path tmp;

    private String saved;

    @BeforeEach
    void remember() {
        saved = System.getProperty("mason.exitflow.enabled");
    }

    @AfterEach
    void restore() {
        if (saved == null) {
            System.clearProperty("mason.exitflow.enabled");
        } else {
            System.setProperty("mason.exitflow.enabled", saved);
        }
        System.clearProperty("mason.exitflow.specificFlow");
    }

    private RunManifest run(String tag) throws Exception {
        ConfigLoader loader = new ConfigLoader();
        ScenarioConfig cfg = loader.load(TestFixtures.scenario(SCENARIO));
        try (SimContext ctx = com.masonfire.app.Bootstrap.create(cfg, tmp.resolve("out"), tag, tmp.resolve("logs"))) {
            SimEngine engine = new SimEngine(ctx);
            RunManifest m = engine.run();
            assertTrue(m.errorCodes.isEmpty(), "unexpected errorCodes: " + m.errorCodes);
            return m;
        }
    }

    /** 从 output.json 的轨迹末帧统计撤离人数（metrics.exit_flow 是速率，不是人数）。 */
    private static int evacuated(Path runDir) throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        JsonNode output = mapper.readTree(Files.readAllBytes(runDir.resolve("output.json")));
        Map<String, String> lastState = new HashMap<String, String>();
        for (JsonNode row : output.get("trajectory")) {
            lastState.put(row.get("agentId").asText(), row.get("state").asText());
        }
        int n = 0;
        for (String st : lastState.values()) {
            if ("evacuated".equals(st)) {
                n++;
            }
        }
        return n;
    }

    private static Path runDirOf(RunManifest m, Path outRoot) {
        return outRoot.resolve(m.manifestId);
    }

    @Test
    @DisplayName("AC-M1-15a: V1.1 默认语义 flow-rate —— 全员撤离，manifest 自描述为 flow-rate")
    void defaultSemanticsIsFlowRate() throws Exception {
        System.clearProperty("mason.exitflow.enabled");
        Path out = tmp.resolve("out");
        RunManifest m = run("v11");

        assertEquals(RunManifest.ExitFlow.FLOW_RATE, m.exitFlow.model);
        assertTrue(m.exitFlow.enabled);
        assertEquals(1.3, m.exitFlow.specificFlow.doubleValue(), 1e-9);
        assertEquals("complete", m.simulationStatus);
        assertEquals(30, evacuated(runDirOf(m, out)), "flow-rate 下应全员撤离（不受出口 cell 容量封顶）");

        // manifest 落盘后同样可读
        JsonNode manifest = new ObjectMapper().readTree(
                Files.readAllBytes(runDirOf(m, out).resolve("manifest.json")));
        assertEquals("flow-rate", manifest.get("exitFlow").get("model").asText());
        assertTrue(manifest.get("exitFlow").get("enabled").asBoolean());
    }

    @Test
    @DisplayName("AC-M1-15b: 显式关闭退回 V1.0 —— 撤离人数封顶 12，manifest 标注 capacity-gated")
    void legacySemanticsIsCapacityGated() throws Exception {
        System.setProperty("mason.exitflow.enabled", "false");
        Path out = tmp.resolve("out");
        RunManifest m = run("v10");

        assertEquals(RunManifest.ExitFlow.CAPACITY_GATED, m.exitFlow.model);
        assertFalse(m.exitFlow.enabled);
        assertEquals("timeout", m.simulationStatus, "12 人封顶后剩余 agent 永远走不掉");
        assertEquals(CAPACITY_GATED_CAP, evacuated(runDirOf(m, out)),
                "V1.0 上限由 出口 cell 数 × 单 cell 容量 决定，与通行能力无关");
    }
}
