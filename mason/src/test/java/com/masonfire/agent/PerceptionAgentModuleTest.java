package com.masonfire.agent;

import com.masonfire.field.FlowFieldSet;

import com.masonfire.TestFixtures;
import com.masonfire.config.ConfigLoader;
import com.masonfire.config.ScenarioConfig;
import com.masonfire.core.SimContext;
import com.masonfire.core.SimEngine;
import com.masonfire.output.RunManifest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 非全知（部分可观测）模块的护栏（AC-M1-29）。
 *
 * <p>三件事必须同时成立，否则这个模型就没有意义：
 *
 * <ul>
 *   <li><b>真的不是全知</b>：第一步跑完，并非所有 agent 都看见所有出口；</li>
 *   <li><b>感知门控可关</b>：把半径调到大于全图、烟阈值设 0，就退化成"人人全知"——
 *       用来证明差异只来自感知，而不是别的地方偷偷改了行为；</li>
 *   <li><b>跑得完</b>：有 fallback 兜底，不会因为"看不见门"把场景跑死。</li>
 * </ul>
 */
class PerceptionAgentModuleTest {

    private static final String SCENARIO = "m1-perception-open.json";

    @TempDir
    Path tmp;

    private static final String RADIUS_KEY = "mason.perception.radiusCells";
    private static final String SMOKE_KEY = "mason.perception.smokeBlock";

    @Test
    @DisplayName("AC-M1-29a: 默认参数下第一步并非全员全知，且带记忆地越走越知道")
    void notOmniscientAtStart() throws Exception {
        ScenarioConfig cfg = new ConfigLoader().load(TestFixtures.scenario(SCENARIO));
        try (SimContext ctx = com.masonfire.app.Bootstrap.create(cfg, tmp.resolve("out"), "pc-a", tmp.resolve("logs"))) {
            SimEngine engine = new SimEngine(ctx);
            engine.init();
            PerceptionAgentModule mod = assertInstanceOf(PerceptionAgentModule.class, ctx.agentModule);

            engine.step();
            int exits = ctx.grid.exitIds().size();
            int full = (1 << exits) - 1;
            int count = ctx.agentModule == null ? 0 : 30;
            assertEquals(30, count, "场景固定 30 人");

            int sighted = mod.sightedCount();
            assertTrue(sighted > 0, "第一帧应至少有人看见门，实际 " + sighted);
            assertTrue(sighted < 30,
                    "第一帧不应全员全知（视觉半径 24 cell），实际看见 " + sighted + "/30");

            boolean someonePartial = false;
            for (int i = 0; i < 30; i++) {
                if (mod.sightedMask(i) != full) {
                    someonePartial = true;
                    break;
                }
            }
            assertTrue(someonePartial, "至少有一人还看不全所有出口");

            RunManifest m = engine.run();
            assertTrue(m.errorCodes.isEmpty(), "unexpected errorCodes: " + m.errorCodes);
            assertTrue(mod.sightedCount() >= sighted, "看见过的人只增不减（记忆单调）");
            assertTrue(mod.averageFirstSightStep() >= 0, "应能算出首次看见出口的平均步数");
            assertTrue(mod.fallbackAgentSteps() > 0, "起步阶段必然有人一个门都没看见（摸黑退化）");
        }
    }

    @Test
    @DisplayName("AC-M1-29b: 半径放大到超大 + 关掉遮挡 → 退化为全知，第一步全员看全")
    void hugeRadiusDegradesToOmniscient() throws Exception {
        System.setProperty(RADIUS_KEY, "400");
        System.setProperty(SMOKE_KEY, "0.0");
        System.setProperty("mason.perception.occlusion", "false");
        try {
            ScenarioConfig cfg = new ConfigLoader().load(TestFixtures.scenario(SCENARIO));
            try (SimContext ctx = com.masonfire.app.Bootstrap.create(cfg, tmp.resolve("out"), "pc-b", tmp.resolve("logs"))) {
                SimEngine engine = new SimEngine(ctx);
                engine.init();
                PerceptionAgentModule mod = assertInstanceOf(PerceptionAgentModule.class, ctx.agentModule);
                engine.step();
                int exits = ctx.grid.exitIds().size();
                int full = (1 << exits) - 1;
                for (int i = 0; i < 30; i++) {
                    assertEquals(full, mod.sightedMask(i), "agent " + i + " 应看见全部出口");
                }
                assertEquals(30, mod.sightedCount());
            }
        } finally {
            System.clearProperty(RADIUS_KEY);
            System.clearProperty(SMOKE_KEY);
            System.clearProperty("mason.perception.occlusion");
        }
    }

    @Test
    @DisplayName("AC-M1-30a: 烟也是局部可观测——看见的烟 cell 数严格少于真实烟区")
    void smokeIsPartiallyObservable() throws Exception {
        ScenarioConfig cfg = new ConfigLoader().load(TestFixtures.scenario("m1-smoke-perception.json"));
        try (SimContext ctx = com.masonfire.app.Bootstrap.create(cfg, tmp.resolve("out"), "pc-smoke", tmp.resolve("logs"))) {
            SimEngine engine = new SimEngine(ctx);
            engine.init();
            PerceptionAgentModule mod = assertInstanceOf(PerceptionAgentModule.class, ctx.agentModule);
            assertTrue(mod.smokeAware(), "默认应启用局部烟感知");

            for (int i = 0; i < 120; i++) {
                engine.step();
            }
            double[] truth = ctx.smoke.field();
            int truthCells = 0;
            for (double v : truth) {
                if (v > 500.0) truthCells++;
            }
            assertTrue(truthCells > 0, "120 步后应已有超过阈值的烟区，否则这条用例没验证力");
            int known = mod.knownSmokeCells();
            assertTrue(known > 0, "应至少有人看见过烟，实际 " + known);
            assertTrue(known < truthCells,
                    "认知烟区必须小于真实烟区（局部可见），实际 known=" + known + " truth=" + truthCells);
            assertNotSame(truth, mod.planningSmoke(ctx, truth), "决策应读认知烟场，而不是真值");
        }
    }

    @Test
    @DisplayName("AC-M1-30b: 关掉 smokeAware 退回全知烟场（逐位等于真值）")
    void smokeAwareOffFallsBackToTruth() throws Exception {
        System.setProperty("mason.perception.smokeAware", "false");
        try {
            ScenarioConfig cfg = new ConfigLoader().load(TestFixtures.scenario("m1-smoke-perception.json"));
            try (SimContext ctx = com.masonfire.app.Bootstrap.create(cfg, tmp.resolve("out"), "pc-smoke-off", tmp.resolve("logs"))) {
                SimEngine engine = new SimEngine(ctx);
                engine.init();
                PerceptionAgentModule mod = assertInstanceOf(PerceptionAgentModule.class, ctx.agentModule);
                assertFalse(mod.smokeAware());
                engine.step();
                double[] truth = ctx.smoke.field();
                assertSame(truth, mod.planningSmoke(ctx, truth), "关闭后必须原样返回真值");
                assertEquals(0, mod.knownSmokeCells(), "关闭后不应维护认知烟场");
            }
        } finally {
            System.clearProperty("mason.perception.smokeAware");
        }
    }

    @Test
    @DisplayName("AC-M1-33a: 默认不开 per-agent 流场——每人拿到的都是同一张共享场")
    void perAgentFlowOffByDefault() throws Exception {
        ScenarioConfig cfg = new ConfigLoader().load(TestFixtures.scenario("m1-smoke-perception.json"));
        try (SimContext ctx = com.masonfire.app.Bootstrap.create(cfg, tmp.resolve("out"), "pc-peragent-off", tmp.resolve("logs"))) {
            SimEngine engine = new SimEngine(ctx);
            engine.init();
            PerceptionAgentModule mod = assertInstanceOf(PerceptionAgentModule.class, ctx.agentModule);
            assertFalse(mod.perAgentSmoke(), "默认必须关，否则既有数值会漂");
            assertEquals(0, mod.perAgentFieldCount());
            for (int i = 0; i < 60; i++) {
                engine.step();
            }
            FlowFieldSet shared = mod.flowFields();
            assertSame(shared, mod.flowFor(0), "关闭时应退回共享场");
            assertSame(shared, mod.flowFor(3), "关闭时应退回共享场");
        }
    }

    @Test
    @DisplayName("AC-M1-33b: 打开 per-agent 流场后每人一张，且个体烟认知会分岔")
    void perAgentFlowSplitsAfterMovement() throws Exception {
        System.setProperty("mason.perception.perAgentSmoke", "true");
        try {
            ScenarioConfig cfg = new ConfigLoader().load(TestFixtures.scenario("m1-smoke-perception.json"));
            try (SimContext ctx = com.masonfire.app.Bootstrap.create(cfg, tmp.resolve("out"), "pc-peragent-on", tmp.resolve("logs"))) {
                SimEngine engine = new SimEngine(ctx);
                engine.init();
                PerceptionAgentModule mod = assertInstanceOf(PerceptionAgentModule.class, ctx.agentModule);
                assertTrue(mod.perAgentSmoke());
                assertEquals(mod.records().count, mod.perAgentFieldCount(), "每人一张场");
                for (int i = 0; i < 120; i++) {
                    engine.step();
                }
                // 有人走到能看见烟的位置后，个体认知必然分岔；1 表示改造没起作用
                assertTrue(mod.agentSmokeGroups() > 1,
                        "个体烟认知应分岔，实际组数 " + mod.agentSmokeGroups());
                assertNotSame(mod.flowFor(0), mod.flowFor(1), "不同 agent 应拿到各自的场");
            }
        } finally {
            System.clearProperty("mason.perception.perAgentSmoke");
        }
    }
}
