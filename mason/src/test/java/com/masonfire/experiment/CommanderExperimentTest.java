package com.masonfire.experiment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.masonfire.TestFixtures;
import com.masonfire.config.ConfigLoader;
import com.masonfire.config.ScenarioConfig;
import com.masonfire.llm.LlmCallRecorder;
import com.masonfire.llm.LlmClient;
import com.masonfire.llm.LlmClients;
import com.masonfire.llm.LlmException;
import com.masonfire.llm.LlmReply;
import com.masonfire.llm.LlmRequest;
import com.masonfire.llm.RecordingLlmClient;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * V1.3 M4 三臂对照实验（{@link CommanderExperiment}）单测。
 *
 * <p>为什么必须测回放一致性：LLM 臂的结论要写进论文/文档，如果「录制→回放」跑出来的决策日志
 * 或最终指标有任何一位不同，那实验就不可复现。这里用离线桩当「模型」，验证：
 * none 臂零决策零干预；heuristic 臂的决策数与日志行数一致；llm 臂经 Recording→Replay 后
 * 指标与决策日志逐字段一致。
 */
class CommanderExperimentTest {

    private static final ObjectMapper M = new ObjectMapper();

    @TempDir
    Path tmp;

    /** 确定性桩模型：每次都给出同一条合法 guidance（exit-north）。 */
    private static final class StubLlm implements LlmClient {
        final AtomicInteger calls = new AtomicInteger();

        @Override
        public boolean available() {
            return true;
        }

        @Override
        public LlmReply complete(LlmRequest req) throws LlmException {
            calls.incrementAndGet();
            String content = "{\"severity\":\"warning\",\"situation\":\"北侧出口排队\",\"risks\":[\"排队\"],"
                    + "\"suggestions\":[{\"action\":\"guidance\",\"params\":{\"exitId\":\"exit-north\"},"
                    + "\"why\":\"桩：固定分流\",\"expectedEffect\":\"分流\",\"confidence\":0.6}]}";
            return new LlmReply(content, "stub-model", 5L, 10, 20);
        }
    }

    private ScenarioConfig scenario() throws Exception {
        return new ConfigLoader().load(TestFixtures.scenario("m1-smoke-basic.json"));
    }

    private static Path decisionsOf(Path outRoot) throws Exception {
        try (Stream<Path> w = Files.walk(outRoot)) {
            return w.filter(p -> p.getFileName().toString().equals("llm-decisions.jsonl")).findFirst().orElse(null);
        }
    }

    @Test
    @DisplayName("none 臂：无决策、无干预、无决策日志；结果字段自洽")
    void noneArmIsClean() throws Exception {
        Path out = tmp.resolve("none");
        CommanderExperiment.ArmResult r = CommanderExperiment.runArm(
                scenario(), out, tmp.resolve("logs"), "none", 5, null, "none");
        assertEquals("none", r.arm);
        assertTrue("complete".equals(r.status) || "timeout".equals(r.status), "臂应正常跑完: " + r.status);
        assertEquals(0, r.decisions);
        assertEquals(0, r.actionsApplied);
        assertEquals(0, r.actionsFailed);
        assertEquals(0, r.llmCalls);
        assertEquals(20, r.totalAgents);
        assertTrue(r.evacuated + r.incapacitated + r.stuck + r.activeAtEnd <= r.totalAgents);
        // none 臂不建决策日志
        try (Stream<Path> w = Files.walk(out)) {
            assertFalse(w.anyMatch(p -> p.getFileName().toString().equals("llm-decisions.jsonl")), "none 臂不应写决策日志");
        }
        // toJson 含核心字段
        ObjectNode j = r.toJson();
        assertEquals("none", j.path("arm").asText());
        assertEquals(0, j.path("decisions").asInt());
        assertTrue(j.has("evacFinishTimeSec"));
    }

    @Test
    @DisplayName("heuristic 臂：可完整跑完；决策数=日志行数，落地数=日志 ok 动作数")
    void heuristicArmRuns() throws Exception {
        Path out = tmp.resolve("heur");
        CommanderExperiment.ArmResult r = CommanderExperiment.runArm(
                scenario(), out, tmp.resolve("logs-h"), "heuristic", 5, null, "heuristic");
        assertEquals("heuristic", r.arm);
        assertTrue("complete".equals(r.status) || "timeout".equals(r.status), "臂应正常跑完: " + r.status);
        assertEquals(0, r.llmCalls, "规则臂不调用模型");
        assertEquals(20, r.totalAgents);
        Path log = decisionsOf(out);
        if (r.decisions == 0) {
            assertTrue(log == null || Files.readAllLines(log, StandardCharsets.UTF_8).isEmpty());
            return;
        }
        assertNotNull(log, "有决策就应写 llm-decisions.jsonl");
        List<String> lines = Files.readAllLines(log, StandardCharsets.UTF_8);
        assertEquals(r.decisions, lines.size(), "决策数应等于日志行数");
        int okCount = 0;
        for (String line : lines) {
            JsonNode row = M.readTree(line);
            assertEquals("heuristic", row.path("arm").asText());
            assertTrue(row.path("ok").asBoolean(), line);
            for (JsonNode a : row.path("actions")) {
                if (a.path("ok").asBoolean()) {
                    okCount++;
                }
            }
        }
        assertEquals(r.actionsApplied, okCount, "落地成功数应等于日志里 ok 的动作数");
    }

    @Test
    @DisplayName("llm 臂：录制→回放后最终指标与决策日志逐字段一致（实验可复现）")
    void llmArmReplayIsBitIdentical() throws Exception {
        Path recordFile = tmp.resolve("calls").resolve("llm-calls.jsonl");
        StubLlm stub = new StubLlm();
        LlmClient rec = new RecordingLlmClient(stub, new LlmCallRecorder(recordFile));
        CommanderExperiment.ArmResult live = CommanderExperiment.runArm(
                scenario(), tmp.resolve("live"), tmp.resolve("logs-live"), "llm", 5, rec, "llm");
        assertTrue("complete".equals(live.status) || "timeout".equals(live.status), "live 应正常跑完: " + live.status);
        assertTrue(live.llmCalls > 0, "应至少调用一次模型（每 5 步一次决策）");
        assertEquals(stub.calls.get(), live.llmCalls);
        assertTrue(live.llmCalls <= 200 / 5, "决策次数不超过步数/间隔: " + live.llmCalls);
        assertTrue(live.decisions >= live.llmCalls - 1, "每次调用都应落到一条决策（最后一步可能未及采样）");

        Path liveLog = decisionsOf(tmp.resolve("live"));
        assertNotNull(liveLog, "llm 臂应写决策日志");

        LlmClient replay = LlmClients.replay(recordFile);
        assertTrue(replay.available(), "回放客户端应可用");
        CommanderExperiment.ArmResult rep = CommanderExperiment.runArm(
                scenario(), tmp.resolve("replay"), tmp.resolve("logs-rep"), "llm", 5, replay, "llm");
        assertTrue("complete".equals(rep.status) || "timeout".equals(rep.status), "replay 应正常跑完: " + rep.status);

        // 最终指标逐项一致
        assertEquals(live.finalStep, rep.finalStep);
        assertEquals(live.evacuated, rep.evacuated);
        assertEquals(live.incapacitated, rep.incapacitated);
        assertEquals(live.stuck, rep.stuck);
        assertEquals(live.activeAtEnd, rep.activeAtEnd);
        assertEquals(live.totalReroutes, rep.totalReroutes);
        assertEquals(live.evacFinishTimeSec, rep.evacFinishTimeSec);
        assertEquals(live.avgWaitingSteps, rep.avgWaitingSteps);
        assertEquals(live.decisions, rep.decisions);
        assertEquals(live.actionsApplied, rep.actionsApplied);
        assertEquals(live.actionsFailed, rep.actionsFailed);
        assertEquals(live.llmCalls, rep.llmCalls);

        // 决策日志除去时间戳/耗时/模型名后逐字段一致
        Path repLog = decisionsOf(tmp.resolve("replay"));
        assertNotNull(repLog);
        List<JsonNode> a = normalized(Files.readAllLines(liveLog, StandardCharsets.UTF_8));
        List<JsonNode> b = normalized(Files.readAllLines(repLog, StandardCharsets.UTF_8));
        assertEquals(a.size(), b.size());
        for (int i = 0; i < a.size(); i++) {
            assertEquals(a.get(i), b.get(i), "第 " + i + " 条决策不一致");
        }
    }

    private static List<JsonNode> normalized(List<String> lines) throws Exception {
        List<JsonNode> out = new ArrayList<JsonNode>();
        for (String line : lines) {
            ObjectNode n = (ObjectNode) M.readTree(line);
            n.remove("at");
            n.remove("latencyMs");
            n.remove("model");
            out.add(n);
        }
        return out;
    }
}