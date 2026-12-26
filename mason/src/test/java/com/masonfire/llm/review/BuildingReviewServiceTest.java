package com.masonfire.llm.review;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.masonfire.llm.LlmClient;
import com.masonfire.llm.LlmException;
import com.masonfire.llm.LlmReply;
import com.masonfire.llm.LlmRequest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** V3-14：全楼同场 AI 诊断（摘要构造 / 解析规范化 / 服务重试与审计）单元测试。 */
class BuildingReviewServiceTest {

    private static final ObjectMapper M = new ObjectMapper();

    @TempDir
    Path tmp;

    @Test
    @DisplayName("摘要构造：L1..L4 统一成 F1..F4，保留折展出口分布与边界，不改数值")
    void digestBuilderNormalizesFloors() throws Exception {
        JsonNode summary = M.readTree("{" +
                "\"ok\":true,\"building\":\"teaching-building\"," +
                "\"totals\":{\"floors\":4,\"agents\":112,\"evacuated\":100,\"incapacitated\":12,\"maxEvacCompletionTime\":44.3,\"maxFinalTime\":44.3}," +
                "\"floors\":[" +
                "{\"storey\":\"L1\",\"agents\":28,\"evacuated\":26,\"incapacitated\":2,\"finalTime\":40,\"evacCompletionTime\":40,\"obstacles\":494,\"exits\":4}," +
                "{\"storey\":\"L2\",\"agents\":28,\"evacuated\":24,\"incapacitated\":4,\"finalTime\":41,\"evacCompletionTime\":41,\"obstacles\":480,\"exits\":4}," +
                "{\"storey\":\"L3\",\"agents\":28,\"evacuated\":25,\"incapacitated\":3,\"finalTime\":42,\"evacCompletionTime\":42,\"obstacles\":480,\"exits\":4}," +
                "{\"storey\":\"L4\",\"agents\":28,\"evacuated\":25,\"incapacitated\":3,\"finalTime\":44.3,\"evacCompletionTime\":44.3,\"obstacles\":480,\"exits\":4}" +
                "]," +
                "\"coupled\":{\"model\":\"macro-stair-exit-queue-v1\",\"evacueesConsidered\":100,\"stairMaxWaitSeconds\":1.31,\"groundExitMaxWaitSeconds\":0.64,\"estimatedBuildingEvacTime\":78.5,\"independentMaxFinalTime\":44.3,\"addedSeconds\":34.2}," +
                "\"linked\":{\"available\":true,\"model\":\"folded-whole-building-single-grid-v1\",\"grid\":\"59x124@0.5m\",\"agents\":112,\"exits\":4,\"status\":\"completed\",\"terminationReason\":\"all_terminal\",\"finalTime\":138.5,\"evacuated\":112,\"incapacitated\":0,\"evacCompletionTime\":138.5,\"boundaries\":\"火源/烟气已关闭\"," +
                "\"bySourceFloor\":[{\"floor\":1,\"agents\":28,\"evacuated\":28,\"firstEvacTime\":7.5,\"lastEvacTime\":23.5},{\"floor\":4,\"agents\":28,\"evacuated\":28,\"firstEvacTime\":45.0,\"lastEvacTime\":138.5}]," +
                "\"exitCounts\":{\"exit-right\":68,\"exit-left\":32,\"exit-back\":9,\"exit-front\":3}}}");
        ObjectNode d = BuildingReviewDigestBuilder.build("teaching-building", (ObjectNode) summary);
        assertEquals("teaching-building", d.path("building").asText());
        assertEquals(112, d.path("totals").path("agents").asInt());
        assertEquals(4, d.path("independentFloorRuns").size());
        assertEquals("F1", d.path("independentFloorRuns").get(0).path("floor").asText());
        assertEquals("F4", d.path("independentFloorRuns").get(3).path("floor").asText());
        assertEquals(494, d.path("independentFloorRuns").get(0).path("obstacles").asInt());
        assertEquals("macro-stair-exit-queue-v1", d.path("macroCoupledEstimate").path("model").asText());
        assertEquals(78.5, d.path("macroCoupledEstimate").path("estimatedBuildingEvacTime").asDouble(), 1e-9);
        assertEquals(true, d.path("foldedSameSceneSim").path("available").asBoolean());
        assertEquals("F1", d.path("foldedSameSceneSim").path("bySourceFloor").get(0).path("floor").asText());
        assertEquals("F4", d.path("foldedSameSceneSim").path("bySourceFloor").get(1).path("floor").asText());
        assertEquals(68, d.path("foldedSameSceneSim").path("exitCounts").path("exit-right").asInt());
        assertTrue(d.path("foldedSameSceneSim").path("boundaries").asText().contains("火源"));
        assertTrue(d.path("fieldNotes").path("independentFloorRuns").asText().contains("obstacles"));
        String facts = d.path("keyFacts").toString();
        assertTrue(facts.contains("全楼同场出口使用合计"), facts);
        assertTrue(facts.contains("最拥挤出口是 exit-right"), facts);
        assertTrue(facts.contains("F4 45.0s→138.5s"), facts);
        assertTrue(facts.contains("不是增加 exit-right 的使用"), facts);
    }

    @Test
    @DisplayName("摘要构造：没有 linked 时显式 available=false，不编造字段")
    void digestBuilderHandlesMissingLinked() throws Exception {
        JsonNode summary = M.readTree("{\"totals\":{\"floors\":1,\"agents\":10},\"floors\":[{\"storey\":\"L1\",\"agents\":10}]}");
        ObjectNode d = BuildingReviewDigestBuilder.build("x", (ObjectNode) summary);
        assertFalse(d.path("foldedSameSceneSim").path("available").asBoolean());
        assertEquals("F1", d.path("independentFloorRuns").get(0).path("floor").asText());
    }

    @Test
    @DisplayName("解析器：markdown 围栏可提取；非法枚举回落；超限截断；置信度夹到 [0,1]")
    void parserNormalizes() {
        StringBuilder bs = new StringBuilder();
        for (int i = 0; i < 6; i++) {
            if (i > 0) bs.append(',');
            bs.append("{\"area\":\"瓶颈").append(i).append("\",\"evidence\":\"依据").append(i).append("\",\"impact\":\"影响\"}");
        }
        StringBuilder rs = new StringBuilder();
        String[] pris = {"high", "medium", "low", "urgent", "high", "low"};
        for (int i = 0; i < 6; i++) {
            if (i > 0) rs.append(',');
            rs.append("{\"priority\":\"").append(pris[i]).append("\",\"target\":\"F4\",\"action\":\"建议").append(i)
                    .append("\",\"confidence\":5}");
        }
        StringBuilder fs = new StringBuilder();
        for (int i = 0; i < 8; i++) {
            if (i > 0) fs.append(',');
            fs.append("{\"floor\":\"F").append(i + 1).append("\",\"note\":\"观察").append(i).append("\"}");
        }
        String json = "```json\n{\"severity\":\"SEVERE\",\"summary\":\"出口不均\",\"bottlenecks\":[" + bs
                + "],\"recommendations\":[" + rs + "],\"floorNotes\":[" + fs + "]}\n```";
        BuildingReviewPrompt.ParseResult pr = BuildingReviewPrompt.Parser.parse(json);
        assertTrue(pr.ok, String.valueOf(pr.error));
        assertEquals("info", pr.parsed.severity);
        assertEquals("出口不均", pr.parsed.summary);
        assertEquals(3, pr.parsed.bottlenecks.size());
        assertEquals(4, pr.parsed.recommendations.size());
        assertEquals("high", pr.parsed.recommendations.get(0).priority);
        // 第 4 条原始 priority="urgent" 不在白名单 → 回落 medium
        assertEquals("medium", pr.parsed.recommendations.get(3).priority);
        assertEquals(4, pr.parsed.recommendations.size(), "条数必须截断到 4");
        assertEquals(5, pr.parsed.floorNotes.size());
        assertEquals(1.0, pr.parsed.recommendations.get(0).confidence, 1e-9);
    }

    @Test
    @DisplayName("解析器：非法 priority 回落 medium；situation 可回退为 summary；失败统一 LLM-006")
    void parserFallbacksAndFailures() {
        BuildingReviewPrompt.ParseResult ok = BuildingReviewPrompt.Parser.parse(
                "{\"situation\":\"平稳\",\"recommendations\":[{\"action\":\"A\",\"priority\":\"urgent\",\"confidence\":-2}]}");
        assertTrue(ok.ok, String.valueOf(ok.error));
        assertEquals("info", ok.parsed.severity);
        assertEquals("平稳", ok.parsed.summary);
        assertEquals("medium", ok.parsed.recommendations.get(0).priority);
        assertEquals(0.0, ok.parsed.recommendations.get(0).confidence, 1e-9);

        for (String bad : new String[]{"", "   ", "not json", "{oops", "{\"severity\":\"info\"}", "[]"}) {
            BuildingReviewPrompt.ParseResult pr = BuildingReviewPrompt.Parser.parse(bad);
            assertFalse(pr.ok, "应失败: " + bad);
            assertNotNull(pr.error);
            assertTrue(pr.error.contains("LLM-006"), pr.error);
        }
    }

    @Test
    @DisplayName("服务：无 key 显式 disabled、零调用、写审计")
    void serviceDisabledNoCall() throws Exception {
        StubLlm stub = new StubLlm(false);
        Path audit = tmp.resolve("audit.jsonl");
        BuildingReviewService svc = new BuildingReviewService(stub, audit);
        assertFalse(svc.available());
        ObjectNode out = svc.analyze("teaching-building", M.createObjectNode());
        assertFalse(out.path("ok").asBoolean());
        assertFalse(out.path("enabled").asBoolean());
        assertEquals("disabled", out.path("status").asText());
        assertTrue(out.path("error").asText().contains("LLM-001"), out.toString());
        assertEquals(0, stub.calls);
        assertTrue(Files.exists(audit));
        JsonNode line = M.readTree(Files.readAllLines(audit, StandardCharsets.UTF_8).get(0));
        assertFalse(line.path("ok").asBoolean());
    }

    @Test
    @DisplayName("服务：首轮合法即完成；attempts=1、model 透出、摘要原文入 result")
    void serviceSuccessFirstAttempt() throws Exception {
        StubLlm stub = new StubLlm(true);
        stub.replies.add("{\"severity\":\"warning\",\"summary\":\"折展同场比独立慢 94.2s，出口右侧占 68/112\","
                + "\"bottlenecks\":[{\"area\":\"首层出口\",\"evidence\":\"exit-right 68 vs exit-front 3\",\"impact\":\"排队\"}],"
                + "\"recommendations\":[{\"priority\":\"high\",\"target\":\"首层右侧出口\",\"action\":\"增设引导分流\",\"reason\":\"人数不均\",\"expectedEffect\":\"降低 138.5s\",\"confidence\":0.7}],"
                + "\"floorNotes\":[{\"floor\":\"F4\",\"note\":\"最后撤离 138.5s\"}]}");
        BuildingReviewService svc = new BuildingReviewService(stub, tmp.resolve("audit.jsonl"));
        ObjectNode digest = M.createObjectNode();
        digest.put("building", "teaching-building");
        ObjectNode out = svc.analyze("teaching-building", digest);
        assertTrue(out.path("ok").asBoolean(), out.toString());
        assertTrue(out.path("enabled").asBoolean());
        assertEquals("ok", out.path("status").asText());
        assertEquals(1, out.path("attempts").asInt());
        assertEquals("stub-model", out.path("model").asText());
        assertEquals(1, stub.calls);
        assertEquals("warning", out.path("review").path("severity").asText());
        assertEquals(1, out.path("review").path("bottlenecks").size());
        assertEquals(1, out.path("review").path("recommendations").size());
        assertEquals("F4", out.path("review").path("floorNotes").get(0).path("floor").asText());
        assertTrue(out.path("latencyMs").asLong() >= 0);
        assertTrue(Files.exists(tmp.resolve("audit.jsonl")));
    }

    @Test
    @DisplayName("服务：首轮解析失败会带错误回喂重试一次；第二次成功则 attempts=2")
    void serviceRepairsOnce() throws Exception {
        StubLlm stub = new StubLlm(true);
        stub.replies.add("不是 JSON");
        stub.replies.add("{\"severity\":\"info\",\"summary\":\"修复成功\",\"bottlenecks\":[],\"recommendations\":[],\"floorNotes\":[]}");
        BuildingReviewService svc = new BuildingReviewService(stub, tmp.resolve("audit.jsonl"));
        ObjectNode out = svc.analyze("teaching-building", M.createObjectNode());
        assertTrue(out.path("ok").asBoolean(), out.toString());
        assertEquals(2, out.path("attempts").asInt());
        assertEquals(2, stub.calls);
        assertEquals("修复成功", out.path("review").path("summary").asText());
        assertTrue(stub.requests.get(1).user.contains("上次输出无法通过解析"), stub.requests.get(1).user);
        assertTrue(stub.requests.get(1).user.contains("LLM-006"), stub.requests.get(1).user);
    }

    @Test
    @DisplayName("服务：两次都解析失败返回 LLM-006；网络/超时类异常不重试")
    void serviceFailureModes() {
        StubLlm twice = new StubLlm(true);
        twice.replies.add("bad");
        twice.replies.add("still bad");
        BuildingReviewService svc2 = new BuildingReviewService(twice, tmp.resolve("a2.jsonl"));
        ObjectNode out2 = svc2.analyze("teaching-building", M.createObjectNode());
        assertFalse(out2.path("ok").asBoolean());
        assertEquals("error", out2.path("status").asText());
        assertEquals(2, out2.path("attempts").asInt());
        assertEquals(2, twice.calls);
        assertTrue(out2.path("error").asText().contains("LLM-006"), out2.toString());

        StubLlm boom = new StubLlm(true);
        boom.failure = new LlmException("LLM-004", "timeout");
        BuildingReviewService svc3 = new BuildingReviewService(boom, tmp.resolve("a3.jsonl"));
        ObjectNode out3 = svc3.analyze("teaching-building", M.createObjectNode());
        assertFalse(out3.path("ok").asBoolean());
        assertEquals(1, boom.calls, "网络/超时类失败不连续重试");
        assertEquals(1, out3.path("attempts").asInt());
        assertTrue(out3.path("error").asText().contains("LLM-004"), out3.toString());
    }

    @Test
    @DisplayName("提示词：kind=building-review、step=0、包含摘要与只读边界规则")
    void promptContainsDigestAndRules() {
        ObjectNode digest = M.createObjectNode();
        digest.put("building", "teaching-building");
        LlmRequest req = BuildingReviewPrompt.request("teaching-building", digest, null);
        assertEquals("building-review", req.kind);
        assertEquals(0, req.step);
        assertTrue(req.system.contains("只能引用摘要里出现的数字与事实"));
        assertTrue(req.system.contains("不能下指令"));
        assertTrue(req.user.contains("teaching-building"));
        assertTrue(req.user.contains("\"building\":\"teaching-building\""));
        assertEquals(1200, req.maxTokens);
    }

    /** 不联网的 LlmClient 桩：按顺序返回预设响应，并记录请求。 */
    static final class StubLlm implements LlmClient {
        final boolean available;
        final List<String> replies = new ArrayList<>();
        final List<LlmRequest> requests = new ArrayList<>();
        int calls = 0;
        LlmException failure;

        StubLlm(boolean available) {
            this.available = available;
        }

        @Override
        public boolean available() {
            return available;
        }

        @Override
        public LlmReply complete(LlmRequest req) throws LlmException {
            calls++;
            requests.add(req);
            if (failure != null) throw failure;
            if (replies.isEmpty()) throw new LlmException("LLM-005", "no stub reply");
            String content = replies.size() > 1 ? replies.remove(0) : replies.get(0);
            return new LlmReply(content, "stub-model", 12, 10, 20);
        }
    }
}