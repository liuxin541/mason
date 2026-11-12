package com.masonfire.analysis;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** FR-17 干预效果分析：报告通过 Schema（AC-17-01）、场景不一致拒绝（AC-17-02）、缺失指标 N/A（AC-17-03）。 */
class CompareReportTest {

    @TempDir
    Path tmp;

    private Path output(String manifestId, String inputHash, int seed, String metricsJson) throws Exception {
        return output(manifestId, inputHash, seed, metricsJson, "[]");
    }

    private Path output(String manifestId, String inputHash, int seed, String metricsJson,
                        String trajectoryJson) throws Exception {
        Path dir = tmp.resolve(manifestId);
        Files.createDirectories(dir);
        String json = "{"
                + "\"runManifest\":{\"manifestId\":\"" + manifestId + "\","
                + "\"inputHash\":\"" + inputHash + "\",\"configHash\":\"" + inputHash + "\","
                + "\"seed\":" + seed + ",\"epsMetric\":0.001},"
                + "\"trajectory\":" + trajectoryJson + ",\"events\":[],\"metrics\":" + metricsJson + "}";
        Path p = dir.resolve("output.json");
        Files.write(p, json.getBytes(StandardCharsets.UTF_8));
        return p;
    }

    /** 两帧同 step 的初始布局（agentId → cell）。 */
    private static String traj(int[][] cells) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < cells.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append("{\"manifestId\":\"m\",\"step\":0,\"time\":0.0,\"agentId\":\"agent-")
                    .append(String.format("%04d", i))
                    .append("\",\"cell\":[").append(cells[i][0]).append(',').append(cells[i][1])
                    .append("],\"velocity\":[0,0],\"state\":\"moving\",\"smokeExposure\":0.0,\"facing\":0}");
        }
        return sb.append(']').toString();
    }

    @Test
    @DisplayName("AC-17-01: 生成对比报告并通过 Schema 校验，数值指标给出 delta")
    void buildsReportWithDelta() throws Exception {
        Path a = output("m1-no-fac-aaaa1111-r1", "hash-1", 7,
                "{\"evac_completion_time\":100.0,\"facility_usage\":{},\"incomplete\":false}");
        Path b = output("m1-fac-bbbb2222-r1", "hash-1", 7,
                "{\"evac_completion_time\":80.0,\"facility_usage\":{\"h1\":50.0},\"incomplete\":false}");

        ObjectNode report = CompareReport.build(a, b);
        assertEquals("m1-no-fac", report.path("scenarioA").asText());
        assertEquals("m1-fac", report.path("scenarioB").asText());
        assertEquals(-20.0, report.path("metrics").path("evac_completion_time").path("delta").asDouble(), 1e-9);
        assertEquals("ok", report.path("metrics").path("evac_completion_time").path("status").asText());
        // build() 内部已调用 Schema 校验；再显式校验一次确保契约稳定
        CompareReport.validate(report);
    }

    @Test
    @DisplayName("AC-17-02: 种子不一致 / 初始布局不一致 → 拒绝生成（CMP-001）")
    void rejectsInconsistentScenarios() throws Exception {
        // 种子不同 → 不可比
        Path a = output("s-a-aaaa1111", "hash-1", 7, "{\"evac_completion_time\":1.0}");
        Path c = output("s-c-cccc3333", "hash-1", 8, "{\"evac_completion_time\":2.0}");
        AnalysisException e2 = assertThrows(AnalysisException.class, () -> CompareReport.build(a, c));
        assertEquals("CMP-001", e2.getCode());

        // 同种子但初始 Agent 布局不同（不同建筑/不同人数）→ 不可比
        Path p = output("s-p-11112222", "hash-1", 7, "{\"evac_completion_time\":1.0}",
                traj(new int[][]{{1, 1}, {2, 1}}));
        Path q = output("s-q-33334444", "hash-1", 7, "{\"evac_completion_time\":2.0}",
                traj(new int[][]{{5, 5}, {6, 5}}));
        AnalysisException e3 = assertThrows(AnalysisException.class, () -> CompareReport.build(p, q));
        assertEquals("CMP-001", e3.getCode());
    }

    @Test
    @DisplayName("AC-17-02 反例：干预配置不同（有/无设施）但场景身份一致 → 允许对比并审计记录")
    void allowsInterventionComparison() throws Exception {
        int[][] layout = {{3, 4}, {4, 4}};
        Path noFac = output("m1-no-fac-aaaa1111-r1", "hash-nofac", 7,
                "{\"evac_completion_time\":100.0,\"facility_usage\":{}}", traj(layout));
        Path withFac = output("m1-fac-bbbb2222-r1", "hash-fac", 7,
                "{\"evac_completion_time\":80.0,\"facility_usage\":{\"h1\":50.0}}", traj(layout));

        ObjectNode report = CompareReport.build(noFac, withFac);
        assertTrue(report.path("applicability").path("interventionChanged").asBoolean(),
                "configHash 差异须标记为干预变量");
        assertEquals(-20.0, report.path("metrics").path("evac_completion_time").path("delta").asDouble(), 1e-9);
    }

    @Test
    @DisplayName("AC-17-03: 一侧缺失指标标 N/A，且 incomplete=true")
    void missingMetricMarkedNA() throws Exception {
        Path a = output("s-a-aaaa1111", "hash-1", 7,
                "{\"evac_completion_time\":10.0,\"exit_flow\":{}}");
        Path b = output("s-b-bbbb2222", "hash-1", 7,
                "{\"evac_completion_time\":12.0,\"exit_flow\":{\"e1\":0.5}}");

        ObjectNode report = CompareReport.build(a, b);
        JsonNode exitFlow = report.path("metrics").path("exit_flow");
        assertEquals("N/A", exitFlow.path("status").asText());
        assertTrue(exitFlow.path("delta").isNull());
        assertTrue(report.path("incomplete").asBoolean());
        assertEquals(2.0, report.path("metrics").path("evac_completion_time").path("delta").asDouble(), 1e-9);
    }

    @Test
    @DisplayName("AC-17-01: 报告可写盘且字段完整")
    void writesReportFile() throws Exception {
        Path a = output("s-a-aaaa1111", "hash-1", 7, "{\"evac_completion_time\":10.0}");
        Path b = output("s-b-bbbb2222", "hash-1", 7, "{\"evac_completion_time\":9.0}");
        Path out = tmp.resolve("report/compare.json");

        CompareReport.write(a, b, out);
        assertTrue(Files.exists(out));
        JsonNode report = new ObjectMapper().readTree(out.toFile());
        assertFalse(report.path("applicability").path("note").asText().isEmpty());
        assertTrue(report.has("inputHash"));
    }
}
