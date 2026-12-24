package com.masonfire.llm.command;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.masonfire.TestFixtures;
import com.masonfire.app.Bootstrap;
import com.masonfire.config.ConfigLoader;
import com.masonfire.config.ScenarioConfig;
import com.masonfire.core.SimContext;
import com.masonfire.core.SimEngine;
import com.masonfire.llm.LlmClient;
import com.masonfire.llm.LlmException;
import com.masonfire.llm.LlmReply;
import com.masonfire.llm.LlmRequest;
import com.masonfire.llm.digest.DigestCollector;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * V1.3 M4 {@link CommanderService} 单测：离线桩 LLM + 真实仿真上下文，不需要网络/密钥。
 *
 * <p>为什么用真实 ctx：指挥员的动作必须真的落到既有干预通道（{@link InterventionOps}），
 * 「异步调模型、下一步在步进线程落地」的时序担保也只有靠真实 step/tick 才能验证。
 */
class CommanderServiceTest {

    private static final ObjectMapper M = new ObjectMapper();

    @TempDir
    Path tmp;

    private SimContext ctx;
    private SimEngine engine;
    private DigestCollector collector;

    @BeforeEach
    void setUp() throws Exception {
        ScenarioConfig cfg = new ConfigLoader().load(TestFixtures.scenario("m1-no-fire.json"));
        ctx = Bootstrap.create(cfg, tmp.resolve("out"), "commander-test", tmp.resolve("logs"));
        collector = new DigestCollector(1, 60, 50, 4);
        ctx.stepObserver = collector;
        engine = new SimEngine(ctx);
        engine.init();
        for (int i = 0; i < 6 && !ctx.terminated; i++) {
            engine.step();
        }
        assertNotNull(collector.latest());
    }

    @AfterEach
    void tearDown() throws Exception {
        if (ctx != null) {
            ctx.close();
        }
    }

    /** 可编程桩：按队列返回内容或抛错，记录收到的请求。 */
    static final class StubLlm implements LlmClient {
        final List<LlmRequest> requests = new CopyOnWriteArrayList<LlmRequest>();
        final Queue<Object> queue = new ConcurrentLinkedQueue<Object>();
        final AtomicInteger completed = new AtomicInteger();
        private final boolean available;

        StubLlm() {
            this(true);
        }

        StubLlm(boolean available) {
            this.available = available;
        }

        @Override
        public boolean available() {
            return available;
        }

        @Override
        public LlmReply complete(LlmRequest req) throws LlmException {
            requests.add(req);
            Object next = queue.poll();
            if (next instanceof LlmException) {
                throw (LlmException) next;
            }
            if (next == null) {
                throw new LlmException("LLM-003", "桩没有更多预设回答");
            }
            completed.incrementAndGet();
            return new LlmReply(String.valueOf(next), "stub-model", 1L, 10, 20);
        }
    }

    /** 记录落地调用并把动作真的交给 {@link InterventionOps}（与无头实验同一收口）。 */
    private final class RecordingApplier implements CommanderService.Applier {
        final List<String> actions = new CopyOnWriteArrayList<String>();
        final List<String> params = new CopyOnWriteArrayList<String>();

        @Override
        public String apply(String action, java.util.Map<String, String> p) {
            actions.add(action);
            params.add(String.valueOf(p));
            return InterventionOps.apply(ctx, action, p, "llm");
        }
    }

    private String goodJson(String exitId) {
        return "{\"severity\":\"warning\",\"situation\":\"西侧排队\",\"risks\":[\"排队\"],"
                + "\"suggestions\":[{\"action\":\"guidance\",\"params\":{\"exitId\":\"" + exitId + "\"},"
                + "\"why\":\"该出口 assignedActive 高\",\"expectedEffect\":\"分流\",\"confidence\":0.7}]}";
    }

    private static void await(BooleanSupplier cond, long timeoutMs) throws InterruptedException {
        long end = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < end) {
            if (cond.getAsBoolean()) {
                return;
            }
            Thread.sleep(10);
        }
        assertTrue(cond.getAsBoolean(), "等待条件超时");
    }

    @Test
    @DisplayName("模式校验：默认 off；未知模式拒绝；无模型时 llm 拒绝且保持原模式")
    void modeValidation() throws Exception {
        StubLlm down = new StubLlm(false);
        CommanderService svc = new CommanderService(collector, down, tmp.resolve("d.jsonl"), null);
        try {
            assertEquals(CommanderService.MODE_OFF, svc.mode());
            assertFalse(svc.setMode("bogus"));
            assertTrue(svc.statusJson().path("lastError").asText().contains("未知指挥模式"), svc.statusJson().toString());
            assertFalse(svc.setMode("llm"));
            assertEquals(CommanderService.MODE_OFF, svc.mode(), "无模型时 llm 不应生效");
            assertTrue(svc.statusJson().path("lastError").asText().contains("MASON_LLM_API_KEY"));
            assertTrue(svc.setMode("heuristic"));
            assertEquals(CommanderService.MODE_HEURISTIC, svc.mode());
            assertTrue(svc.setMode("off"));
            assertEquals(CommanderService.MODE_OFF, svc.mode());
            com.fasterxml.jackson.databind.node.ObjectNode st = svc.statusJson();
            assertTrue(st.path("modes").isMissingNode(), "状态快照本身不带说明字段（由 withHint 注入）");
            assertTrue(svc.withHint(st).path("hint").asText().contains("MASON_LLM_API_KEY"));
        } finally {
            svc.close();
        }
    }

    @Test
    @DisplayName("off 模式：tick 不做任何事（不调模型、不落地、不写决策日志）")
    void offIsNoop() throws Exception {
        StubLlm llm = new StubLlm();
        RecordingApplier ap = new RecordingApplier();
        Path log = tmp.resolve("llm").resolve("decisions.jsonl");
        CommanderService svc = new CommanderService(collector, llm, log, ap, 1, 2, 5);
        try {
            svc.tick();
            svc.tick();
            assertTrue(llm.requests.isEmpty());
            assertTrue(ap.actions.isEmpty());
            assertEquals(0, svc.statusJson().path("decisions").asInt());
            assertFalse(Files.exists(log));
        } finally {
            svc.close();
        }
    }

    @Test
    @DisplayName("llm 模式：异步调模型→下一步 tick 落地到既有干预通道→写 llm-decisions.jsonl")
    void llmModeAppliesOnNextTick() throws Exception {
        String exitId = collector.latest().exits.get(0).id;
        StubLlm llm = new StubLlm();
        llm.queue.add(goodJson(exitId));
        RecordingApplier ap = new RecordingApplier();
        Path log = tmp.resolve("llm").resolve("decisions.jsonl");
        CommanderService svc = new CommanderService(collector, llm, log, ap, 1, 2, 5);
        try {
            assertTrue(svc.setMode("llm"));
            svc.tick(); // 发起异步调用
            await(() -> llm.completed.get() >= 1 && !svc.isInFlight(), 3000);
            assertEquals(0, svc.statusJson().path("actionsApplied").asInt(), "模型返回时尚未落地（等下一步 tick）");
            assertEquals("commander", llm.requests.get(0).kind);
            assertTrue(llm.requests.get(0).user.contains("\"population\""), "用户提示应内含摘要 JSON");
            assertTrue(llm.requests.get(0).system.contains("指挥"), "系统提示应为指挥员角色");

            svc.tick(); // 步进线程落地上一轮决策
            assertEquals(1, ap.actions.size());
            assertEquals("guidance", ap.actions.get(0));
            assertTrue(ap.params.get(0).contains(exitId));
            assertEquals(1, svc.statusJson().path("decisions").asInt());
            assertEquals(1, svc.statusJson().path("actionsApplied").asInt());
            assertEquals(0, svc.statusJson().path("actionsFailed").asInt());
            assertEquals(1, svc.statusJson().path("callsUsed").asInt());

            assertTrue(Files.exists(log));
            List<String> lines = Files.readAllLines(log, StandardCharsets.UTF_8);
            assertEquals(1, lines.size());
            JsonNode row = M.readTree(lines.get(0));
            assertEquals("llm", row.path("arm").asText());
            assertTrue(row.path("ok").asBoolean(), row.toString());
            assertEquals(1, row.path("actionsApplied").asInt());
            assertEquals("guidance", row.path("actions").get(0).path("action").asText());
            assertTrue(row.path("actions").get(0).path("ok").asBoolean());
            assertEquals(exitId, row.path("actions").get(0).path("params").path("exitId").asText());
            assertTrue(row.path("actions").get(0).path("why").asText().length() > 0);

            // 同一采样步不会重复触发
            svc.tick();
            assertEquals(1, llm.requests.size());
        } finally {
            svc.close();
        }
    }

    @Test
    @DisplayName("llm 坏输出：解析失败也记一条 ok=false 决策，不落地任何动作，lastError 带 LLM-006")
    void llmParseErrorIsLogged() throws Exception {
        StubLlm llm = new StubLlm();
        llm.queue.add("这不是 JSON");
        RecordingApplier ap = new RecordingApplier();
        Path log = tmp.resolve("llm").resolve("decisions.jsonl");
        CommanderService svc = new CommanderService(collector, llm, log, ap, 1, 2, 5);
        try {
            assertTrue(svc.setMode("llm"));
            svc.tick();
            await(() -> llm.completed.get() >= 1 && !svc.isInFlight(), 3000);
            svc.tick();
            assertTrue(ap.actions.isEmpty(), "解析失败不应落地任何动作");
            assertEquals(1, svc.statusJson().path("decisions").asInt());
            assertEquals(0, svc.statusJson().path("actionsApplied").asInt());
            assertTrue(svc.statusJson().path("lastError").asText().startsWith("LLM-006"), svc.statusJson().toString());
            assertFalse(svc.statusJson().path("lastDecision").path("ok").asBoolean());
            assertEquals(1, Files.readAllLines(log, StandardCharsets.UTF_8).size());
        } finally {
            svc.close();
        }
    }

    @Test
    @DisplayName("模型调用异常：记一条 ok=false 决策，错误码透传；预算用尽后不再发起调用")
    void llmErrorAndBudget() throws Exception {
        String exitId = collector.latest().exits.get(0).id;
        StubLlm llm = new StubLlm();
        llm.queue.add(new LlmException("LLM-004", "timeout"));
        llm.queue.add(goodJson(exitId));
        RecordingApplier ap = new RecordingApplier();
        Path log = tmp.resolve("llm").resolve("decisions.jsonl");
        CommanderService svc = new CommanderService(collector, llm, log, ap, 1, 2, 1);
        try {
            assertTrue(svc.setMode("llm"));
            svc.tick();
            await(() -> llm.requests.size() >= 1 && !svc.isInFlight(), 3000);
            svc.tick();
            assertEquals(1, svc.statusJson().path("decisions").asInt());
            assertEquals(0, svc.statusJson().path("actionsApplied").asInt());
            assertTrue(svc.statusJson().path("lastError").asText().startsWith("LLM-004"), svc.statusJson().toString());

            // 走到下一个采样步：maxCalls=1 已用尽，不再发起调用
            engine.step();
            svc.tick();
            Thread.sleep(100);
            assertEquals(1, llm.requests.size(), "预算用尽后不应再调模型");
            assertEquals(1, svc.statusJson().path("callsUsed").asInt());
        } finally {
            svc.close();
        }
    }

    @Test
    @DisplayName("heuristic 模式：同步决策、不触碰 LLM；动作经 InterventionOps 落地并留痕")
    void heuristicModeNeverTouchesLlm() throws Exception {
        StubLlm llm = new StubLlm();
        RecordingApplier ap = new RecordingApplier();
        Path log = tmp.resolve("llm").resolve("decisions.jsonl");
        CommanderService svc = new CommanderService(collector, llm, log, ap, 1, 2, 5);
        try {
            assertTrue(svc.setMode("heuristic"));
            svc.tick();
            assertTrue(llm.requests.isEmpty(), "规则臂绝不应调用模型");
            assertEquals(0, svc.statusJson().path("callsUsed").asInt());
            int decisions = svc.statusJson().path("decisions").asInt();
            assertEquals(ap.actions.size(), svc.statusJson().path("actionsApplied").asInt() + svc.statusJson().path("actionsFailed").asInt());
            if (decisions > 0) {
                assertTrue(Files.exists(log), "触发了规则就应写决策日志");
                JsonNode row = M.readTree(Files.readAllLines(log, StandardCharsets.UTF_8).get(0));
                assertEquals("heuristic", row.path("arm").asText());
            }
        } finally {
            svc.close();
        }
    }
}