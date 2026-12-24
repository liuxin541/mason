package com.masonfire.llm.advice;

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

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * V1.3 {@link AnalystService} 单测：离线桩 LLM，不需要网络/密钥。
 */
class AnalystServiceTest {

    @TempDir
    Path tmp;

    private SimContext ctx;
    private DigestCollector collector;

    @BeforeEach
    void setUp() throws Exception {
        ScenarioConfig cfg = new ConfigLoader().load(TestFixtures.scenario("m1-no-fire.json"));
        ctx = Bootstrap.create(cfg, tmp.resolve("out"), "advice-test", tmp.resolve("logs"));
        collector = new DigestCollector(1, 60, 50, 4);
        ctx.stepObserver = collector;
        SimEngine engine = new SimEngine(ctx);
        engine.init();
        for (int i = 0; i < 6 && !ctx.terminated; i++) {
            engine.step();
        }
    }

    @AfterEach
    void tearDown() throws Exception {
        if (ctx != null) {
            ctx.close();
        }
    }

    /** 可编程桩：按队列返回内容或抛错，记录收到的请求；可选闸门阻塞。 */
    static final class StubLlm implements LlmClient {
        final List<LlmRequest> requests = new CopyOnWriteArrayList<LlmRequest>();
        final Queue<Object> queue = new ConcurrentLinkedQueue<Object>();
        final AtomicInteger completed = new AtomicInteger();
        volatile CountDownLatch gate;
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
            CountDownLatch g = gate;
            if (g != null) {
                try {
                    g.await(3, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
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

    private String goodJson(String exitId) {
        return "{\"severity\":\"warning\",\"situation\":\"E 出口附近拥堵\",\"risks\":[\"排队\"],"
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
    @DisplayName("成功路径：请求带 kind=advice 与摘要 step，结果落 llm-analysis.jsonl")
    void okPath() throws Exception {
        String exitId = collector.latest().exits.get(0).id;
        StubLlm llm = new StubLlm();
        llm.queue.add(goodJson(exitId));
        Path log = tmp.resolve("llm").resolve("analysis.jsonl");
        AnalystService svc = new AnalystService(collector, llm, log, 10, 0L);
        try {
            assertTrue(svc.available());
            assertTrue(svc.request(true));
            await(() -> "ok".equals(svc.latest().status), 3000);
            AnalystService.View v = svc.latest();
            assertEquals(collector.latest().step, v.step);
            assertNull(v.error);
            assertNotNull(v.advice);
            assertEquals(Advice.SEVERITY_WARNING, v.advice.severity);
            assertEquals(1, v.advice.suggestions.size());
            assertEquals("guidance", v.advice.suggestions.get(0).action);
            assertEquals(exitId, v.advice.suggestions.get(0).param("exitId"));
            assertEquals(1, v.callsUsed);
            assertEquals(1, llm.requests.size());
            assertEquals("advice", llm.requests.get(0).kind);
            assertEquals(collector.latest().step, llm.requests.get(0).step);
            assertTrue(llm.requests.get(0).user.contains("\"population\""), "用户提示应内含摘要 JSON");
            assertTrue(llm.requests.get(0).system.contains("guidance"), "系统提示应列出动作白名单");

            assertTrue(Files.exists(log));
            List<String> lines = Files.readAllLines(log);
            assertEquals(1, lines.size());
            JsonNode row = new ObjectMapper().readTree(lines.get(0));
            assertTrue(row.path("ok").asBoolean());
            assertEquals(collector.latest().step, row.path("step").asInt());
            assertEquals(1, row.path("suggestionCount").asInt());
            assertEquals("guidance", row.path("actions").get(0).asText());

            // 最新的 JSON 视图可直接输出
            assertEquals("ok", svc.latestJson().path("status").asText());
            assertEquals("warning", svc.latestJson().path("advice").path("severity").asText());
        } finally {
            svc.close();
        }
    }

    @Test
    @DisplayName("失败路径：LLM 抛错→error 带错误码；随后可重试；坏 JSON→LLM-006")
    void errorAndRetry() throws Exception {
        String exitId = collector.latest().exits.get(0).id;
        StubLlm llm = new StubLlm();
        llm.queue.add(new LlmException("LLM-002", "HTTP 500: upstream"));
        llm.queue.add(goodJson(exitId));
        llm.queue.add("这不是 JSON");
        AnalystService svc = new AnalystService(collector, llm, tmp.resolve("a.jsonl"), 10, 0L);
        try {
            assertTrue(svc.request(true));
            await(() -> "error".equals(svc.latest().status), 3000);
            assertTrue(svc.latest().error.startsWith("LLM-002"), "实际: " + svc.latest().error);
            assertNull(svc.latest().advice);

            assertTrue(svc.request(true), "失败后仍可重试");
            await(() -> "ok".equals(svc.latest().status), 3000);
            assertEquals(2, svc.latest().callsUsed);

            assertTrue(svc.request(true));
            await(() -> "error".equals(svc.latest().status) && svc.latest().callsUsed == 3, 3000);
            assertTrue(svc.latest().error.startsWith("LLM-006"), "实际: " + svc.latest().error);
        } finally {
            svc.close();
        }
    }

    @Test
    @DisplayName("预算：达到 maxCalls 后不再发起，状态 budget_exhausted")
    void budget() throws Exception {
        String exitId = collector.latest().exits.get(0).id;
        StubLlm llm = new StubLlm();
        llm.queue.add(goodJson(exitId));
        llm.queue.add(goodJson(exitId));
        AnalystService svc = new AnalystService(collector, llm, tmp.resolve("a.jsonl"), 1, 0L);
        try {
            assertTrue(svc.request(true));
            await(() -> "ok".equals(svc.latest().status), 3000);
            assertTrue(svc.request(true));
            assertEquals("budget_exhausted", svc.latest().status);
            assertEquals(1, llm.requests.size(), "预算用尽后不得再调用模型");
        } finally {
            svc.close();
        }
    }

    @Test
    @DisplayName("未配置：available=false，tick/request 都不动作，状态 disabled")
    void disabled() {
        StubLlm llm = new StubLlm(false);
        AnalystService svc = new AnalystService(collector, llm, tmp.resolve("a.jsonl"), 10, 0L);
        try {
            assertFalse(svc.available());
            assertFalse(svc.request(true));
            svc.tick();
            assertEquals("disabled", svc.latest().status);
            assertEquals(0, llm.requests.size());
        } finally {
            svc.close();
        }
    }

    @Test
    @DisplayName("节流：tick 在最小间隔内不重复发起")
    void throttle() throws Exception {
        String exitId = collector.latest().exits.get(0).id;
        StubLlm llm = new StubLlm();
        llm.queue.add(goodJson(exitId));
        llm.queue.add(goodJson(exitId));
        AnalystService svc = new AnalystService(collector, llm, tmp.resolve("a.jsonl"), 10, 60_000L);
        try {
            svc.tick();
            await(() -> "ok".equals(svc.latest().status), 3000);
            svc.tick();
            svc.tick();
            Thread.sleep(80);
            assertEquals(1, llm.requests.size(), "间隔未到，tick 不应再次发起");
        } finally {
            svc.close();
        }
    }

    @Test
    @DisplayName("合并：调用进行中再次 request → 完成后补一次；进行中 tick 不排队")
    void coalesce() throws Exception {
        String exitId = collector.latest().exits.get(0).id;
        StubLlm llm = new StubLlm();
        llm.queue.add(goodJson(exitId));
        llm.queue.add(goodJson(exitId));
        CountDownLatch gate = new CountDownLatch(1);
        llm.gate = gate;
        AnalystService svc = new AnalystService(collector, llm, tmp.resolve("a.jsonl"), 10, 0L);
        try {
            assertTrue(svc.request(true));
            await(() -> llm.requests.size() == 1, 2000);
            svc.tick();               // 进行中：不排队
            assertTrue(svc.request(true)); // 显式请求：标记 pending
            gate.countDown();
            await(() -> llm.requests.size() == 2, 3000);
            await(() -> "ok".equals(svc.latest().status) && svc.latest().callsUsed == 2, 3000);
            Thread.sleep(50);
            assertEquals(2, llm.requests.size());
        } finally {
            svc.close();
        }
    }
}