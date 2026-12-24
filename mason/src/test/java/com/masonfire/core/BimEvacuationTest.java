package com.masonfire.core;

import com.masonfire.spi.AgentOutput;

import com.masonfire.TestFixtures;
import com.masonfire.config.ConfigLoader;
import com.masonfire.config.ScenarioConfig;
import com.masonfire.output.RunManifest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * BIM 真实样例（`一号办公楼1.ifc` 1F）必须能跑完，AC-M1-24。
 *
 * <p>背景：该场景原来 `maxSteps=200`，而实际疏散需要 ~676 步，于是永远 `timeout`、
 * `evacuated` 停在 0~15/20，看着像"BIM 跑不动"。根因是**步数预算**，不是几何。
 * 这条用例把"预算必须覆盖一次完整疏散"钉住：以后谁把 maxSteps 调回去，这里立刻红。
 */
class BimEvacuationTest {

    private static final String SCENARIO = "bim-office-1f.json";

    @TempDir
    Path tmp;

    @Test
    @DisplayName("AC-M1-24: BIM 1F 场景在预算内到达 all_terminal，出口由 IFC 外门派生")
    void officeEvacuates() throws Exception {
        ScenarioConfig cfg = new ConfigLoader().load(TestFixtures.scenarioDir("bim", SCENARIO));
        RunManifest m;
        int evacuated = 0;
        int incap = 0;
        try (SimContext ctx = com.masonfire.app.Bootstrap.create(cfg, tmp.resolve("out"), "bim")) {
            SimEngine engine = new SimEngine(ctx);
            engine.init();
            assertEquals(4, ctx.exitCountInitial, "1F 外门应派生 4 个出口");

            while (!ctx.terminated && ctx.step < cfg.simulation.maxSteps) {
                engine.step();
            }
            Map<String, Object> metrics = ctx.runWriter.metrics();
            Object incapAny = metrics.get("incapacitated_count");
            incap = incapAny instanceof Number ? ((Number) incapAny).intValue() : 0;
            // 指标在 finalize 前取（shutdown 会清空 records）；incapacitated_count 在未全撤离时为 null，
            // 所以终态计数以帧为准，指标只作交叉参考
            evacuated = countEvacuated(ctx);
            incap = Math.max(incap, countState(ctx, "incapacitated"));
            ctx.terminated = true;
            m = engine.finalizeRun();
        }

        assertEquals("all_terminal", m.terminationReason,
                "预算不足会让场景永远 timeout（原 200 步 vs 实需 ~676）: finalStep=" + m.finalStep);
        assertTrue(m.finalStep < cfg.simulation.maxSteps, "不应靠撞上限才终止");
        assertTrue(evacuated > 0, "应有人通过 IFC 派生的出口撤离，实际 " + evacuated);
        assertEquals(20, evacuated + incap, "全部人员应进入终态: 撤离 " + evacuated + " + 失能 " + incap);
    }

    private static int countEvacuated(SimContext ctx) {
        return countState(ctx, "evacuated");
    }

    @Test
    @DisplayName("AC-M1-26: BIM 低伤亡实验版——基线零失能、全员撤离，干预对照才有信噪比")
    void lowRiskBenchIsClean() throws Exception {
        ScenarioConfig cfg = new ConfigLoader().load(TestFixtures.scenarioDir("bim", "bim-office-1f-lowrisk.json"));
        int evacuated;
        int incap;
        int finalStep;
        try (SimContext ctx = com.masonfire.app.Bootstrap.create(cfg, tmp.resolve("low"), "low")) {
            SimEngine engine = new SimEngine(ctx);
            engine.init();
            assertEquals(4, ctx.exitCountInitial);
            while (!ctx.terminated && ctx.step < cfg.simulation.maxSteps) {
                engine.step();
            }
            evacuated = countEvacuated(ctx);
            incap = countState(ctx, "incapacitated");
            finalStep = ctx.step;
            ctx.terminated = true;
            engine.finalizeRun();
        }
        // 高伤亡版（bim-office-1f-coord）基线 5 例失能、差异被死伤噪声吃掉；这版必须干净
        assertEquals(0, incap, "低伤亡实验版基线不应有失能");
        assertEquals(20, evacuated, "全员应撤离，实际 " + evacuated);
        assertTrue(finalStep < cfg.simulation.maxSteps, "预算要留够（实测 ~616 步，maxSteps=2500）");
    }

    private static int countState(SimContext ctx, String state) {
        int n = 0;
        for (AgentOutput.AgentFrame f : ctx.agentModule.collectOutput().frames) {
            if (state.equals(f.state)) {
                n++;
            }
        }
        return n;
    }
}
