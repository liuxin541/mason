package com.masonfire.experiment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.masonfire.config.ConfigException;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** FR-12 批量实验对接：结果数量（AC-12-01）、失败清单含错误码（AC-12-02）、重跑一致（AC-12-03）。 */
class SweepRunnerTest {

    @TempDir
    Path tmp;

    private static final String BASE = "{"
            + "\"scenarioId\":\"sweep-tiny\",\"schemaVersion\":\"1.0.0\","
            + "\"building\":{\"bimFormat\":\"json-geometry-v1\",\"origin\":[0,0,0],\"gridMax\":[500,500]},"
            + "\"grid\":{\"nx\":10,\"ny\":10,\"cellSizeM\":0.5},"
            + "\"agents\":{\"count\":0,\"seed\":7,\"moduleId\":\"default\",\"spawnMode\":\"random\"},"
            + "\"behavior\":{\"maxCellsPerStep\":2,\"cellCapacity\":2},"
            + "\"pathing\":{\"recomputeInterval\":50},"
            + "\"exits\":[{\"exitId\":\"e1\",\"width\":1.0,\"cells\":[[9,5]]}],"
            + "\"simulation\":{\"maxSteps\":100,\"maxTime\":1200.0,\"timeStep\":0.1},"
            + "\"outputs\":{\"metrics\":[]}}";

    private Path writeBase() throws Exception {
        Path p = tmp.resolve("base.json");
        Files.write(p, BASE.getBytes(StandardCharsets.UTF_8));
        return p;
    }

    private Path writeSweep(Path base, String paramsJson) throws Exception {
        Path p = tmp.resolve("sweep.json");
        String json = "{\"base\":\"" + base.toString().replace("\\", "\\\\") + "\",\"params\":" + paramsJson + "}";
        Files.write(p, json.getBytes(StandardCharsets.UTF_8));
        return p;
    }

    @Test
    @DisplayName("AC-12-01: 参数笛卡尔积生成预期数量的独立结果")
    void generatesCartesianProduct() throws Exception {
        Path base = writeBase();
        Path sweep = writeSweep(base, "{\"behavior.maxCellsPerStep\":[1,2],\"pathing.recomputeInterval\":[10,20]}");

        SweepRunner.Outcome o = SweepRunner.run(sweep, tmp.resolve("out"), tmp.resolve("logs"));

        assertEquals(4, o.total);
        assertEquals(4, o.succeeded.size());
        assertTrue(o.failed.isEmpty(), "全部应成功: " + o.failed.size());
        assertTrue(Files.exists(o.summaryPath));

        JsonNode summary = new ObjectMapper().readTree(o.summaryPath.toFile());
        assertEquals(4, summary.path("total").asInt());
        assertEquals(4, summary.path("results").size());
        for (JsonNode r : summary.path("results")) {
            assertTrue(r.path("manifestId").asText().startsWith("sweep-tiny-"));
            assertTrue(r.path("environmentDigest").asText().length() == 64, "每次运行须有独立 digest");
        }
    }

    @Test
    @DisplayName("AC-12-02: 非法扫描参数整体拒绝并指出项")
    void invalidParameterPathRejected() throws Exception {
        Path base = writeBase();
        Path sweep = writeSweep(base, "{\"nonexistent.field\":[1]}");

        ConfigException e = assertThrows(ConfigException.class,
                () -> SweepRunner.run(sweep, tmp.resolve("out"), tmp.resolve("logs")));
        assertEquals("CFG-001", e.code());
        assertTrue(e.getMessage().contains("nonexistent.field") || e.render().contains("nonexistent.field"));
    }

    @Test
    @DisplayName("AC-12-02: 部分失败保留成功结果并汇总失败清单（含 errorCode）")
    void partialFailureKeepsSuccesses() throws Exception {
        Path base = writeBase();
        // maxCellsPerStep=9 违反 1..3 → 该组合 CFG-008，其余组合成功
        Path sweep = writeSweep(base, "{\"behavior.maxCellsPerStep\":[1,9]}");

        SweepRunner.Outcome o = SweepRunner.run(sweep, tmp.resolve("out"), tmp.resolve("logs"));

        assertEquals(2, o.total);
        assertEquals(1, o.succeeded.size());
        assertEquals(1, o.failed.size());
        assertEquals("CFG-008", o.failed.get(0).errorCode);

        JsonNode summary = new ObjectMapper().readTree(o.summaryPath.toFile());
        assertEquals(1, summary.path("failures").size());
        assertEquals("CFG-008", summary.path("failures").get(0).path("errorCode").asText());
    }

    @Test
    @DisplayName("AC-12-03: 同一扫描描述重跑结果一致（configHash + digest）")
    void rerunIsReproducible() throws Exception {
        Path base = writeBase();
        Path sweep = writeSweep(base, "{\"behavior.maxCellsPerStep\":[1,2]}");

        SweepRunner.Outcome first = SweepRunner.run(sweep, tmp.resolve("out1"), tmp.resolve("logs1"));
        SweepRunner.Outcome second = SweepRunner.run(sweep, tmp.resolve("out2"), tmp.resolve("logs2"));

        assertEquals(first.succeeded.size(), second.succeeded.size());
        for (int i = 0; i < first.succeeded.size(); i++) {
            assertEquals(first.succeeded.get(i).configHash, second.succeeded.get(i).configHash);
            assertEquals(first.succeeded.get(i).environmentDigest, second.succeeded.get(i).environmentDigest);
        }
    }
}
