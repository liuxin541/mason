package com.masonfire.core;

import com.masonfire.TestFixtures;
import com.masonfire.config.ConfigLoader;
import com.masonfire.config.ScenarioConfig;
import com.masonfire.facility.WindowPlugin;
import com.masonfire.output.RunManifest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 运行期人工封堵出口（{@code /blockExit} 的内核语义，AC-M1-22）。
 *
 * <p>要点不是"cell 变墙"本身，而是三个副作用必须由内核统一收口：
 * {@code exitSetVersion+1}（模块据此重算出口分配）、L1 流场重算（否则人继续往墙里走）、
 * 一条 {@code agent_reroute(exit_set_changed)} 审计事件。这里单步驱动，
 * 所以能断言"封堵后的下一帧"应当发生什么，而不必等整跑结束。
 */
class ExitBlockTest {

    private static final String SCENARIO = "m1-coordinated-open.json";

    @TempDir
    Path tmp;

    @Test
    @DisplayName("AC-M1-22a: 中途封堵出口——版本号+1、事件留痕，且全员仍能撤离")
    void blockMidRun() throws Exception {
        ScenarioConfig cfg = new ConfigLoader().load(TestFixtures.scenario(SCENARIO));
        int exitsBefore;
        int exitsAfter;
        int versionBefore;
        int versionAfter;
        RunManifest m;
        try (SimContext ctx = com.masonfire.app.Bootstrap.create(cfg, tmp.resolve("out"), "blk", tmp.resolve("logs"))) {
            SimEngine engine = new SimEngine(ctx);
            engine.init();

            // 先跑 20 步：人要已经在路上，封堵才有意义
            for (int i = 0; i < 20 && !ctx.terminated; i++) {
                engine.step();
            }
            assertFalse(ctx.terminated, "20 步内不应终止");

            exitsBefore = WindowPlugin.countActiveExits(ctx.grid);
            versionBefore = ctx.exitSetVersion;
            assertTrue(exitsBefore >= 3, "场景应有三个出口，实际 " + exitsBefore);

            // 模拟控制器：把 exit-west 的 cell 全部置为不可通行，再交给内核收口
            int idx = ctx.grid.exitIds().indexOf("exit-west");
            assertTrue(idx >= 0, "场景应含 exit-west");
            int closed = 0;
            for (int i = 0; i < ctx.grid.size(); i++) {
                if (ctx.grid.exitIndexAt(i) == idx && ctx.grid.clearExitAt(i)) {
                    closed++;
                }
            }
            assertEquals(2, closed, "exit-west 应为 2 cell");
            ctx.pendingExitChange = true;

            // 下一帧应先收口再重算
            engine.step();
            exitsAfter = WindowPlugin.countActiveExits(ctx.grid);
            versionAfter = ctx.exitSetVersion;
            assertEquals(exitsBefore - 1, exitsAfter, "可用出口数应减 1");
            assertEquals(versionBefore + 1, versionAfter, "内核应把版本号 +1，模块才知该重算");
            assertTrue(hasRerouteEvent(ctx.runWriter.events()),
                    "应收口写 agent_reroute(exit_set_changed): " + ctx.runWriter.events());

            // 标记是一次性的：下一帧不应再报一次出口变化
            engine.step();
            assertEquals(versionAfter, ctx.exitSetVersion, "pendingExitChange 只能消费一次");
            assertFalse(ctx.pendingExitChange);

            while (!ctx.terminated) {
                engine.step();
            }
            m = engine.finalizeRun();
            assertFalse(Boolean.TRUE.equals(ctx.runWriter.metrics().get("incomplete")),
                    "封堵后应全员撤离完成，metrics=" + ctx.runWriter.metrics());
        }

        assertFalse(m.errorCodes.contains("SIM-002"), "封堵不应制造无解/超时: " + m.errorCodes);
        assertEquals("all_terminal", m.terminationReason,
                "封堵后仍应全员撤离，实际 " + m.terminationReason + "，finalStep=" + m.finalStep);
        assertTrue(m.exitCountFinal < m.exitCountInitial,
                "manifest 出口数量应下降: " + m.exitCountInitial + " -> " + m.exitCountFinal);
    }

    @Test
    @DisplayName("AC-M1-22b: 无干预时不多报出口变化——版本号保持稳定")
    void noChangeNoBump() throws Exception {
        ScenarioConfig cfg = new ConfigLoader().load(TestFixtures.scenario(SCENARIO));
        try (SimContext ctx = com.masonfire.app.Bootstrap.create(cfg, tmp.resolve("out"), "blk-noop", tmp.resolve("logs"))) {
            SimEngine engine = new SimEngine(ctx);
            engine.init();
            int v0 = ctx.exitSetVersion;
            for (int i = 0; i < 10 && !ctx.terminated; i++) {
                engine.step();
            }
            assertEquals(v0, ctx.exitSetVersion, "无设施变化、无人工干预时版本号必须稳定");
            engine.finalizeRun();
        }
    }

    private static boolean hasRerouteEvent(List<Map<String, Object>> events) {
        for (Map<String, Object> e : events) {
            if ("agent_reroute".equals(String.valueOf(e.get("eventType")))
                    && "exit_set_changed".equals(String.valueOf(e.get("reason")))) {
                return true;
            }
        }
        return false;
    }
}
