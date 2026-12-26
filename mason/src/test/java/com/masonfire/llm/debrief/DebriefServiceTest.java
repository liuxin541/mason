package com.masonfire.llm.debrief;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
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
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** V3-15：仿真复盘报告（摘要聚合 / 解析规范化 / 服务重试与审计）单元测试。 */
class DebriefServiceTest {

    private static final ObjectMapper M = new ObjectMapper();

    @TempDir
    Path tmp;

    private static ObjectNode runInfo(boolean finalized) {
        ObjectNode run = M.createObjectNode();
        run.put("scenarioId", "m1-smoke");
        run.put("moduleId", "default");
        run.put("finalized", finalized);
        run.put("terminated", true);
        run.put("step", 120);
        run.put("time", 12.0);
        run.put("terminationReason", "all_terminal");
        return run;
    }

    private static ObjectNode digestSample() {
        ObjectNode d = M.createObjectNode();
        ObjectNode pop = d.putObject("population");
        pop.put("total", 10).put("active", 0).put("evacuated", 8).put("incapacitated", 1).put("stuck", 1)
                .put("avgWaitingSteps", 1.5).put("totalReroutes", 3);
        ObjectNode exp = d.putObject("smokeExposure");
        exp.put("mean", 0.4).put("p50", 0.2).put("p90", 1.1).put("max", 2.0);
        ObjectNode cg = d.putObject("congestion");
        cg.put("maxCellOccupancy", 6).put("crowdedCells", 4);
        cg.putArray("hotCells").addObject().put("x", 1).put("y", 2).put("count", 5);
        ArrayNode exits = d.putArray("exits");
        exits.addObject().put("id", "exit-left").put("index", 0).put("width", 1.5).put("assignedActive", 0)
                .put("evacuated", 6).put("recentFlowPerSec", 0);
        exits.addObject().put("id", "exit-right").put("index", 1).put("width", 1.5).put("assignedActive", 0)
                .put("evacuated", 2).put("recentFlowPerSec", 0);
        d.putArray("events").addObject().put("step", 10).put("type", "incapacitated").put("detail", "agent-3");
        return d;
    }

    private static ObjectNode outputSample() throws Exception {
        return (ObjectNode) M.readTree("{\"metrics\":{" +
                "\"evac_completion_time\":42.5,\"incapacitated_count\":1,\"stuck_agent_count\":1," +
                "\"avg_waiting_steps\":1.5,\"incomplete\":false," +
                "\"reroute_count\":{\"a\":1,\"b\":2,\"c\":0}," +
                "\"smoke_exposure\":{\"a\":0.5,\"b\":1.5,\"c\":2.5}," +
                "\"exit_flow\":{\"exit-left\":0.4,\"exit-right\":0.2}," +
                "\"congestion_density\":{\"1,2\":8.0,\"3,4\":4.0}}}");
    }

    @Test
    @DisplayName("摘要聚合：局面/导出/干预/指挥汇成事实，逐 agent 大 map 不进入摘要")
    void digestAggregatesFacts() throws Exception {
        List<String> iv = new ArrayList<>();
        iv.add("{\"step\":2,\"time\":0.2,\"type\":\"guidance_set\",\"exitId\":\"exit-right\",\"exitIndex\":1,\"applied\":true}");
        iv.add("{\"step\":3,\"time\":0.3,\"type\":\"guidance_set\",\"exitId\":\"exit-left\",\"exitIndex\":0,\"applied\":true}");
        iv.add("not-json");
        iv.add("{\"step\":4,\"time\":0.4,\"type\":\"hold\",\"applied\":false}");
        ObjectNode commander = M.createObjectNode();
        commander.put("mode", "heuristic").put("decisions", 5).put("actionsApplied", 4).put("actionsFailed", 1);
        ObjectNode d = DebriefDigestBuilder.build(runInfo(true), digestSample(), outputSample(), commander, iv);

        assertEquals("m1-smoke", d.path("run").path("scenarioId").asText());
        assertEquals(true, d.path("run").path("finalized").asBoolean());
        assertEquals(10, d.path("population").path("total").asInt());
        assertEquals(80.0, d.path("derived").path("evacuatedRatePct").asDouble(), 1e-9);
        assertFalse(d.path("derived").path("allEvacuated").asBoolean());
        assertTrue(d.path("derived").path("hasIncapacitated").asBoolean());
        assertTrue(d.path("derived").path("hasFinalMetrics").asBoolean());
        assertEquals(6, d.path("congestion").path("maxCellOccupancy").asInt());
        assertEquals(1, d.path("congestion").path("hotCellsCount").asInt());
        assertEquals(2, d.path("exits").size());
        assertEquals("exit-left", d.path("exits").get(0).path("id").asText());

        JsonNode fm = d.path("finalMetrics");
        assertEquals(42.5, fm.path("evac_completion_time").asDouble(), 1e-9);
        assertEquals(1, fm.path("incapacitated_count").asInt());
        assertEquals(3, fm.path("rerouteTotal").asInt());
        assertEquals(2.5, fm.path("smokeExposureMax").asDouble(), 1e-9);
        assertEquals(1.5, fm.path("smokeExposureMean").asDouble(), 1e-9);
        assertEquals(0.4, fm.path("exit_flow").path("exit-left").asDouble(), 1e-9);
        assertFalse(fm.has("reroute_count"), "逐 agent 大 map 不应进入摘要");
        assertFalse(fm.has("smoke_exposure"), "逐 agent 大 map 不应进入摘要");
        assertFalse(fm.has("congestion_density"), "拥堵坐标表不应进入摘要");
        assertEquals("output.json", d.path("metricsSource").asText());

        JsonNode inter = d.path("interventions");
        assertEquals(3, inter.path("total").asInt());
        assertEquals(2, inter.path("applied").asInt());
        assertEquals(1, inter.path("notApplied").asInt());
        assertEquals(1, inter.path("malformed").asInt());
        assertEquals(2, inter.path("byType").path("guidance_set").asInt());
        assertEquals(1, inter.path("byType").path("hold").asInt());
        assertEquals(3, inter.path("recent").size());
        assertEquals("heuristic", d.path("commander").path("mode").asText());
        assertEquals(5, d.path("commander").path("decisions").asInt());

        String facts = d.path("keyFacts").toString();
        assertTrue(facts.contains("当前局面（最新采样）：总 10 人"), facts);
        assertTrue(facts.contains("未全撤：总 10 人中已撤离 8"), facts);
        assertTrue(d.path("fieldNotes").path("recentFlowPerSec").asText().contains("不能据此判定全程流量低"), d.toString());
        assertTrue(facts.contains("exit-left=6"), facts);
        assertTrue(facts.contains("output.json 最终指标"), facts);
        assertTrue(facts.contains("干预记录：共 3 条"), facts);
        assertTrue(facts.contains("在线指挥：mode=heuristic"), facts);
        assertFalse(facts.contains("尚未收尾"), "finalized=true 不应出现未收尾提示: " + facts);
    }

    @Test
    @DisplayName("摘要聚合：无采样/无 output 时显式 null 与禁止编造提示；未收尾标注阶段性")
    void digestMissingSourcesExplicit() {
        ObjectNode d = DebriefDigestBuilder.build(runInfo(false), null, null, null,
                Arrays.asList("", "bad-json"));
        assertTrue(d.has("population") && d.path("population").isNull());
        assertTrue(d.has("exits") && d.path("exits").isNull());
        assertFalse(d.path("derived").path("sampled").asBoolean());
        assertFalse(d.path("derived").path("hasFinalMetrics").asBoolean());
        assertTrue(d.path("finalMetrics").isNull());
        assertEquals("live_digest", d.path("metricsSource").asText());
        assertEquals("off", d.path("commander").path("mode").asText());
        assertEquals(0, d.path("interventions").path("total").asInt());
        assertEquals(1, d.path("interventions").path("malformed").asInt());
        String facts = d.path("keyFacts").toString();
        assertTrue(facts.contains("尚无局面采样摘要"), facts);
        assertTrue(facts.contains("禁止编造"), facts);
        assertTrue(facts.contains("尚未收尾"), facts);
        assertTrue(facts.contains("干预记录：无"), facts);
    }

    @Test
    @DisplayName("摘要聚合：干预保留最多 8 条 recent，并按实际条数计数")
    void digestCapsRecentInterventions() {
        List<String> iv = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            iv.add("{\"step\":" + i + ",\"type\":\"guidance_set\",\"applied\":true}");
        }
        ObjectNode d = DebriefDigestBuilder.build(runInfo(false), digestSample(), null,
                M.createObjectNode().put("mode", "llm"), iv);
        assertEquals(12, d.path("interventions").path("total").asInt());
        assertEquals(8, d.path("interventions").path("recent").size());
        assertEquals(4, d.path("interventions").path("recent").get(0).path("step").asInt(), "recent 应取最后 8 条");
    }

    @Test
    @DisplayName("解析器：markdown 围栏可提取；非法枚举回落；超限截断；置信度夹到 [0,1]")
    void parserNormalizes() {
        StringBuilder ss = new StringBuilder();
        for (int i = 0; i < 6; i++) {
            if (i > 0) ss.append(',');
            ss.append("\"优点").append(i).append("\"");
        }
        StringBuilder ps = new StringBuilder();
        for (int i = 0; i < 5; i++) {
            if (i > 0) ps.append(',');
            ps.append("{\"issue\":\"问题").append(i).append("\",\"evidence\":\"证据").append(i).append("\",\"impact\":\"影响\"}");
        }
        StringBuilder rs = new StringBuilder();
        String[] pris = {"high", "medium", "low", "urgent", "high"};
        for (int i = 0; i < 5; i++) {
            if (i > 0) rs.append(',');
            rs.append("{\"priority\":\"").append(pris[i]).append("\",\"target\":\"出口\",\"action\":\"建议").append(i)
                    .append("\",\"confidence\":5}");
        }
        String json = "```json\n{\"verdict\":\"partially\",\"summary\":\"阶段性复盘：出口不均\",\"strengths\":[" + ss
                + "],\"problems\":[" + ps + "],\"recommendations\":[" + rs
                + "],\"nextExperiments\":[\"实验1\",\"实验2\",\"实验3\",\"实验4\"]}\n```";
        DebriefPrompt.ParseResult pr = DebriefPrompt.Parser.parse(json);
        assertTrue(pr.ok, String.valueOf(pr.error));
        assertEquals("inconclusive", pr.parsed.verdict, "非法 verdict 回落 inconclusive");
        assertEquals("阶段性复盘：出口不均", pr.parsed.summary);
        assertEquals(4, pr.parsed.strengths.size());
        assertEquals(3, pr.parsed.problems.size());
        assertEquals(4, pr.parsed.recommendations.size());
        assertEquals("high", pr.parsed.recommendations.get(0).priority);
        assertEquals("medium", pr.parsed.recommendations.get(3).priority);
        assertEquals(1.0, pr.parsed.recommendations.get(0).confidence, 1e-9);
        assertEquals(3, pr.parsed.nextExperiments.size());
    }

    @Test
    @DisplayName("解析器：合法枚举保留；summary 回退 conclusion；失败统一 LLM-006")
    void parserFallbacksAndFailures() {
        DebriefPrompt.ParseResult ok = DebriefPrompt.Parser.parse(
                "{\"verdict\":\"partial\",\"conclusion\":\"部分成功\",\"recommendations\":[{\"action\":\"A\",\"priority\":\"urgent\",\"confidence\":-2}]}");
        assertTrue(ok.ok, String.valueOf(ok.error));
        assertEquals("partial", ok.parsed.verdict);
        assertEquals("部分成功", ok.parsed.summary);
        assertEquals("medium", ok.parsed.recommendations.get(0).priority);
        assertEquals(0.0, ok.parsed.recommendations.get(0).confidence, 1e-9);

        // 建筑几何类静态建议（当前运行不可改）由解析器丢弃；运行参数类建议保留
        DebriefPrompt.ParseResult filt = DebriefPrompt.Parser.parse(
                "{\"verdict\":\"partial\",\"summary\":\"过滤静态建议\","
                        + "\"recommendations\":[{\"action\":\"评估并调整出口宽度\",\"target\":\"出口\"},{\"action\":\"增设出口\",\"target\":\"首层\"},{\"action\":\"加大出口引导配额\",\"target\":\"出口引导\"}],"
                        + "\"nextExperiments\":[\"调整出口宽度，比较撤离完成时间\",\"增加一个出口，比较撤离完成时间\",\"把 guidanceQuota 调到 0.7 比较撤离完成时间\"]}");
        assertTrue(filt.ok, String.valueOf(filt.error));
        assertEquals(1, filt.parsed.recommendations.size());
        assertTrue(filt.parsed.recommendations.get(0).action.contains("引导配额"));
        assertEquals(1, filt.parsed.nextExperiments.size());
        assertTrue(filt.parsed.nextExperiments.get(0).contains("guidanceQuota"));

        for (String bad : new String[]{"", "   ", "not json", "{oops", "{\"verdict\":\"success\"}", "[]"}) {
            DebriefPrompt.ParseResult pr = DebriefPrompt.Parser.parse(bad);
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
        DebriefService svc = new DebriefService(stub, audit);
        assertFalse(svc.available());
        ObjectNode out = svc.analyze("m1-smoke", M.createObjectNode());
        assertFalse(out.path("ok").asBoolean());
        assertFalse(out.path("enabled").asBoolean());
        assertEquals("disabled", out.path("status").asText());
        assertTrue(out.path("error").asText().contains("LLM-001"), out.toString());
        assertEquals(0, stub.calls);
        assertTrue(Files.exists(audit));
        JsonNode line = M.readTree(Files.readAllLines(audit, StandardCharsets.UTF_8).get(0));
        assertFalse(line.path("ok").asBoolean());
        assertEquals("m1-smoke", line.path("scenarioId").asText());
    }

    @Test
    @DisplayName("服务：首轮合法即完成；attempts=1、model 透出、摘要原文入 result")
    void serviceSuccessFirstAttempt() throws Exception {
        StubLlm stub = new StubLlm(true);
        stub.replies.add("{\"verdict\":\"partial\",\"summary\":\"8/10 撤离，1 人失能\","
                + "\"strengths\":[\"出口分流有效\"],"
                + "\"problems\":[{\"issue\":\"右出口拥堵\",\"evidence\":\"exit-right=2\",\"impact\":\"延迟\"}],"
                + "\"recommendations\":[{\"priority\":\"high\",\"target\":\"exit-left\",\"action\":\"加大左侧引导配额\",\"reason\":\"人数不均\",\"expectedEffect\":\"提高撤离率\",\"confidence\":0.7}],"
                + "\"nextExperiments\":[\"把 guidanceQuota 从 0.5 调到 0.7 做对照\"]}");
        DebriefService svc = new DebriefService(stub, tmp.resolve("audit.jsonl"));
        ObjectNode digest = M.createObjectNode();
        digest.put("scenarioId", "m1-smoke");
        ObjectNode out = svc.analyze("m1-smoke", digest);
        assertTrue(out.path("ok").asBoolean(), out.toString());
        assertTrue(out.path("enabled").asBoolean());
        assertEquals("ok", out.path("status").asText());
        assertEquals(1, out.path("attempts").asInt());
        assertEquals("stub-model", out.path("model").asText());
        assertEquals(1, stub.calls);
        assertEquals("partial", out.path("review").path("verdict").asText());
        assertEquals(1, out.path("review").path("strengths").size());
        assertEquals(1, out.path("review").path("problems").size());
        assertEquals(1, out.path("review").path("recommendations").size());
        assertEquals(1, out.path("review").path("nextExperiments").size());
        assertTrue(out.path("latencyMs").asLong() >= 0);
        assertTrue(Files.exists(tmp.resolve("audit.jsonl")));
    }

    @Test
    @DisplayName("服务：首轮解析失败会带错误回喂重试一次；第二次成功则 attempts=2")
    void serviceRepairsOnce() throws Exception {
        StubLlm stub = new StubLlm(true);
        stub.replies.add("不是 JSON");
        stub.replies.add("{\"verdict\":\"inconclusive\",\"summary\":\"修复成功\",\"strengths\":[],\"problems\":[],\"recommendations\":[],\"nextExperiments\":[]}");
        DebriefService svc = new DebriefService(stub, tmp.resolve("audit.jsonl"));
        ObjectNode out = svc.analyze("m1-smoke", M.createObjectNode());
        assertTrue(out.path("ok").asBoolean(), out.toString());
        assertEquals(2, out.path("attempts").asInt());
        assertEquals(2, stub.calls);
        assertEquals("修复成功", out.path("review").path("summary").asText());
        assertTrue(stub.requests.get(1).user.contains("上次输出无法通过解析"), stub.requests.get(1).user);
        assertTrue(stub.requests.get(1).user.contains("LLM-006"), stub.requests.get(1).user);
    }

    @Test
    @DisplayName("服务：两次都解析失败返回 LLM-006；网络/超时类异常不重试；缺摘要直接拒绝")
    void serviceFailureModes() {
        StubLlm twice = new StubLlm(true);
        twice.replies.add("bad");
        twice.replies.add("still bad");
        DebriefService svc2 = new DebriefService(twice, tmp.resolve("a2.jsonl"));
        ObjectNode out2 = svc2.analyze("m1-smoke", M.createObjectNode());
        assertFalse(out2.path("ok").asBoolean());
        assertEquals("error", out2.path("status").asText());
        assertEquals(2, out2.path("attempts").asInt());
        assertEquals(2, twice.calls);
        assertTrue(out2.path("error").asText().contains("LLM-006"), out2.toString());

        StubLlm boom = new StubLlm(true);
        boom.failure = new LlmException("LLM-004", "timeout");
        DebriefService svc3 = new DebriefService(boom, tmp.resolve("a3.jsonl"));
        ObjectNode out3 = svc3.analyze("m1-smoke", M.createObjectNode());
        assertFalse(out3.path("ok").asBoolean());
        assertEquals(1, boom.calls, "网络/超时类失败不连续重试");
        assertEquals(1, out3.path("attempts").asInt());
        assertTrue(out3.path("error").asText().contains("LLM-004"), out3.toString());

        StubLlm never = new StubLlm(true);
        DebriefService svc4 = new DebriefService(never, tmp.resolve("a4.jsonl"));
        ObjectNode out4 = svc4.analyze("m1-smoke", null);
        assertFalse(out4.path("ok").asBoolean());
        assertEquals(0, never.calls);
        assertTrue(out4.path("error").asText().contains("LLM-006"), out4.toString());
    }

    @Test
    @DisplayName("提示词：kind=debrief、step=0、包含摘要与只读/防编造规则")
    void promptContainsDigestAndRules() {
        ObjectNode digest = M.createObjectNode();
        digest.put("scenarioId", "m1-smoke");
        LlmRequest req = DebriefPrompt.request(digest, null);
        assertEquals("debrief", req.kind);
        assertEquals(0, req.step);
        assertTrue(req.system.contains("只能引用摘要中出现的数字与事实"));
        assertTrue(req.system.contains("严禁编造"));
        assertTrue(req.system.contains("只读建议"));
        assertTrue(req.system.contains("allEvacuated=false"));
        assertTrue(req.system.contains("recentFlowPerSec"));
        assertTrue(req.user.contains("m1-smoke"));
        assertEquals(1100, req.maxTokens);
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