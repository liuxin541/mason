package com.masonfire.llm.digest;

import com.masonfire.TestFixtures;
import com.masonfire.app.Bootstrap;
import com.masonfire.config.ConfigLoader;
import com.masonfire.config.ScenarioConfig;
import com.masonfire.core.SimContext;
import com.masonfire.core.SimEngine;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * V1.3 {@link StateDigest} / {@link StateDigestBuilder} / {@link DigestCollector} 的离线单测（不需要 LLM）。
 */
class StateDigestTest {

    private static final String SCENARIO = "m1-no-fire.json";

    @TempDir
    Path tmp;

    private SimContext newCtx(String tag) throws Exception {
        ScenarioConfig cfg = new ConfigLoader().load(TestFixtures.scenario(SCENARIO));
        return Bootstrap.create(cfg, tmp.resolve("out-" + tag), "digest-" + tag, tmp.resolve("logs-" + tag));
    }

    @Test
    @DisplayName("按 sampleEverySteps 采样：10 步 → 2 张卡；latest 就是最后一张")
    void samplingCadence() throws Exception {
        try (SimContext ctx = newCtx("cadence")) {
            SimEngine engine = new SimEngine(ctx);
            engine.init();
            DigestCollector collector = new DigestCollector(5, 60, 50, 4);
            ctx.stepObserver = collector;
            for (int i = 0; i < 10 && !ctx.terminated; i++) {
                engine.step();
            }
            List<StateDigest> history = collector.history();
            assertEquals(2, history.size(), "10 步（步号 0..9）每 5 步采样 → 步 0、步 5 两张卡");
            assertEquals(0, history.get(0).step);
            assertEquals(5, history.get(1).step);
            assertNotNull(collector.latest());
            assertEquals(collector.latest().step, history.get(1).step);
        }
    }

    @Test
    @DisplayName("字段口径：人数守恒、出口与配置同数、JSON 含各段且体积受控")
    void digestFields() throws Exception {
        try (SimContext ctx = newCtx("fields")) {
            SimEngine engine = new SimEngine(ctx);
            engine.init();
            DigestCollector collector = new DigestCollector(1, 60, 50, 4);
            ctx.stepObserver = collector;
            for (int i = 0; i < 15 && !ctx.terminated; i++) {
                engine.step();
            }
            StateDigest d = collector.latest();
            assertEquals(ctx.step, d.step);
            assertEquals(20, d.totalAgents);
            assertEquals(d.totalAgents, d.active + d.evacuated + d.incapacitated,
                    "active/evacuated/incapacitated 应互斥且覆盖全员");
            assertEquals(ctx.config.exits.size(), d.exits.size());
            for (int j = 0; j < d.exits.size(); j++) {
                assertEquals(j, d.exits.get(j).index);
                assertEquals(ctx.config.exits.get(j).exitId, d.exits.get(j).id);
            }
            assertEquals(50, d.flowWindowSteps);
            assertTrue(d.exposureP50 <= d.exposureP90, "分位应有序");
            assertTrue(d.exposureP90 <= d.exposureMax, "分位应有序");
            assertTrue(d.hotCells.size() <= 3);
            assertTrue(d.maxCellOccupancy >= 0);

            String json = d.toJsonString();
            for (String key : new String[]{"\"population\"", "\"smokeExposure\"", "\"exits\"", "\"congestion\"",
                    "\"interventions\"", "\"trends\"", "\"events\""}) {
                assertTrue(json.contains(key), "摘要 JSON 缺字段: " + key);
            }
            assertTrue(json.length() < 4000, "摘要体积应受控，实际 " + json.length());
        }
    }

    @Test
    @DisplayName("事件与趋势：广播/停令变更被合成成事件；趋势窗口 = trendLagSamples × 采样间隔")
    void eventsAndTrends() throws Exception {
        try (SimContext ctx = newCtx("events")) {
            SimEngine engine = new SimEngine(ctx);
            engine.init();
            DigestCollector collector = new DigestCollector(1, 60, 50, 4);
            ctx.stepObserver = collector;
            engine.step(); // step 0
            engine.step(); // step 1
            ctx.guidanceExit = 0;
            ctx.guidanceStep = ctx.step + 1;
            engine.step(); // step 2 → 事件 guidance
            ctx.orderHoldSteps = 3;
            ctx.orderHoldStep = ctx.step + 1;
            engine.step(); // step 3 → 事件 hold_order
            engine.step(); // step 4 → 有 4 步前的卡（步 0）可比较

            StateDigest d = collector.latest();
            assertEquals(4, d.step);
            assertEquals(4, d.trends.windowSteps, "trendLagSamples=4 且每步采样 → 窗口 4 步");
            boolean sawGuidance = false;
            boolean sawHold = false;
            for (StateDigest.Event e : d.events) {
                if ("guidance".equals(e.type) && e.detail.contains("exit=0")) {
                    sawGuidance = true;
                }
                if ("hold_order".equals(e.type) && e.detail.contains("steps=3")) {
                    sawHold = true;
                }
            }
            assertTrue(sawGuidance, "应合成 guidance 事件，实际: " + d.events);
            assertTrue(sawHold, "应合成 hold_order 事件，实际: " + d.events);

            ctx.guidanceExit = -1;
            ctx.guidanceStep = ctx.step + 1;
            engine.step(); // step 6 → guidance cleared
            boolean sawCleared = false;
            for (StateDigest.Event e : collector.latest().events) {
                if ("guidance".equals(e.type) && "cleared".equals(e.detail)) {
                    sawCleared = true;
                }
            }
            assertTrue(sawCleared, "应合成 guidance cleared 事件");
        }
    }

    @Test
    @DisplayName("观察者异常被内核隔离：不影响仿真继续步进")
    void observerFailureIsolated() throws Exception {
        try (SimContext ctx = newCtx("boom")) {
            SimEngine engine = new SimEngine(ctx);
            engine.init();
            ctx.stepObserver = c -> {
                throw new IllegalStateException("boom");
            };
            for (int i = 0; i < 3; i++) {
                engine.step();
            }
            assertEquals(2, ctx.step, "观察者抛异常不应中断步进（步号 0..2，共 3 步）");
        }
    }

    @Test
    @DisplayName("确定性：同场景两次运行，同一步的摘要 JSON 逐位一致；不注入观察者时默认 NOOP")
    void deterministicJson() throws Exception {
        String a;
        String b;
        try (SimContext ctx = newCtx("det-a")) {
            SimEngine engine = new SimEngine(ctx);
            engine.init();
            DigestCollector collector = new DigestCollector(1, 60, 50, 4);
            ctx.stepObserver = collector;
            for (int i = 0; i < 12 && !ctx.terminated; i++) {
                engine.step();
            }
            a = collector.latest().toJsonString();
        }
        try (SimContext ctx = newCtx("det-b")) {
            SimEngine engine = new SimEngine(ctx);
            engine.init();
            ctx.stepObserver = new DigestCollector(1, 60, 50, 4);
            for (int i = 0; i < 12 && !ctx.terminated; i++) {
                engine.step();
            }
            b = ((DigestCollector) ctx.stepObserver).latest().toJsonString();
        }
        assertEquals(a, b, "同一场景两次运行的摘要应逐位一致");

        try (SimContext ctx = newCtx("noop")) {
            SimEngine engine = new SimEngine(ctx);
            engine.init();
            assertEquals(ctx.stepObserver, com.masonfire.spi.StepObserver.NOOP, "未注入时应保持默认空实现");
            engine.step();
            assertFalse(ctx.terminated && ctx.step < 1);
        }
    }

    @Test
    @DisplayName("reset 后回到空状态")
    void reset() throws Exception {
        try (SimContext ctx = newCtx("reset")) {
            SimEngine engine = new SimEngine(ctx);
            engine.init();
            DigestCollector collector = new DigestCollector(1, 60, 50, 4);
            ctx.stepObserver = collector;
            engine.step();
            assertNotNull(collector.latest());
            collector.reset();
            assertEquals(null, collector.latest());
            assertTrue(collector.history().isEmpty());
            assertTrue(collector.events().isEmpty());
        }
    }
}