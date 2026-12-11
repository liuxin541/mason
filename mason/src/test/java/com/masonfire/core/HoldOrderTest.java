package com.masonfire.core;

import com.masonfire.TestFixtures;
import com.masonfire.agent.AgentOutput;
import com.masonfire.config.ConfigLoader;
import com.masonfire.config.ScenarioConfig;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 指挥停令（{@code /hold}）的参数与语义（FR-25 / AC-25-01~06）。
 *
 * <p>前四条是纯参数：{@code steps ≤ period}、{@code stagger} 只在占空比下有效、
 * scope 七类枚举。后两条是行为：停令只能写上下文（不能顺手改 agent，也不能把"停"
 * 写成"失能"），占空比按人步结算——错相只改分布，不改总量。
 */
class HoldOrderTest {

    private static final String SCENARIO = "m1-no-fire.json";
    /** 跑的步数：够让 20 人起步走出几格，又不至于全员撤离（逃出后不再计移动，会污染比例）。 */
    private static final int STEPS = 40;

    @TempDir
    Path tmp;

    // ===== 参数 =====

    private static String err(String steps, String scope, String period, String stagger) {
        try {
            HoldSpec.parse(steps, scope, period, stagger);
            return null;
        } catch (HoldSpec.Invalid e) {
            return e.getMessage();
        }
    }

    @Test
    @DisplayName("AC-25-01: steps 0..200，0 表示解除")
    void stepsBoundary() throws Exception {
        HoldSpec clear = HoldSpec.parse("0", null, null, null);
        assertTrue(clear.cleared(), "steps=0 是解除");
        assertEquals("hold_clear", clear.logType());
        assertEquals("all:0", clear.logDetail());

        assertEquals(200, HoldSpec.parse("200", null, null, null).steps, "上界含 200");
        assertEquals("CFG-001: steps 必须在 0..200", err("201", null, null, null));
        assertEquals("CFG-001: steps 必须在 0..200", err("-1", null, null, null));
        assertEquals("CFG-001: steps 必须是整数", err("", null, null, null));
        assertEquals("CFG-001: steps 必须是整数", err("1.5", null, null, null));
    }

    @Test
    @DisplayName("AC-25-02: scope 七类枚举，非法值列出合法集")
    void scopeEnum() throws Exception {
        String[] names = {"all", "odd", "even", "smoky", "clean", "queue", "flow"};
        for (int i = 0; i < names.length; i++) {
            HoldSpec s = HoldSpec.parse("3", names[i], null, null);
            assertEquals(i, s.scope, "scope 码: " + names[i]);
            assertEquals(names[i], s.scopeName);
        }
        assertEquals(0, HoldSpec.parse("3", null, null, null).scope, "缺省为 all");
        assertEquals(0, HoldSpec.parse("3", "ALL", null, null).scope, "大小写不敏感");
        assertEquals(0, HoldSpec.parse("3", "  all  ", null, null).scope, "两端空白应裁剪");
        assertEquals("CFG-001: scope 必须是 all|odd|even|smoky|clean|queue|flow",
                err("3", "half", null, null));
    }

    @Test
    @DisplayName("AC-25-03: period>0 时 steps ≤ period")
    void stepsNotGreaterThanPeriod() throws Exception {
        assertEquals("CFG-001: steps 不能大于 period", err("6", null, "5", null));
        assertEquals(5, HoldSpec.parse("5", null, "5", null).period, "边界允许相等");
        assertEquals(200, HoldSpec.parse("5", null, "200", null).period);
        assertEquals("CFG-001: period 必须在 0..200", err("1", null, "201", null));
        assertEquals("CFG-001: period 必须是整数", err("1", null, "x", null));
        assertEquals(0, HoldSpec.parse("1", null, "", null).period, "空串等于省略");
    }

    @Test
    @DisplayName("AC-25-04: stagger 仅在 period>0 有效")
    void staggerOnlyForDuty() throws Exception {
        assertEquals(1, HoldSpec.parse("2", null, "10", "1").stagger);
        assertEquals(0, HoldSpec.parse("2", null, "10", "0").stagger);
        assertEquals("CFG-001: stagger 只用于占空比（period>0）", err("2", null, null, "1"));
        assertEquals("CFG-001: stagger 只用于占空比（period>0）", err("2", null, "0", "1"));
        assertEquals("CFG-001: stagger 必须是 0 或 1", err("2", null, "10", "2"));
        assertEquals("CFG-001: stagger 必须是 0 或 1", err("2", null, "10", "x"));
    }

    // ===== 行为 =====

    @Test
    @DisplayName("AC-25-05: 停令只写上下文——写字段本身不动人，停也不等于失能")
    void holdOnlyWritesContext() throws Exception {
        ScenarioConfig cfg = new ConfigLoader().load(TestFixtures.scenario(SCENARIO));
        try (SimContext ctx = com.masonfire.app.Bootstrap.create(cfg, tmp.resolve("out"), "hold-ctx", tmp.resolve("logs"))) {
            SimEngine engine = new SimEngine(ctx);
            engine.init();
            for (int i = 0; i < 3 && !ctx.terminated; i++) {
                engine.step();
            }

            Map<String, int[]> before = cells(ctx);
            int v0 = ctx.orderHoldVersion;

            // HTTP 层落字段就是这三句（applyHold 除校验外不碰任何 agent）
            ctx.orderHoldSteps = 5;
            ctx.orderHoldScope = 0;
            ctx.orderHoldPeriod = 0;
            ctx.orderHoldStagger = 0;
            ctx.orderHoldStep = ctx.step;
            ctx.orderHoldVersion = v0 + 1;

            Map<String, int[]> after = cells(ctx);
            assertEquals(before.size(), after.size(), "在场人数不应因写字段变化");
            for (Map.Entry<String, int[]> e : before.entrySet()) {
                assertArrayEquals(e.getValue(), after.get(e.getKey()),
                        "只写停令字段时不得移动任何 agent: " + e.getKey());
            }

            // 跑满停令：全员停 5 步，状态仍是 moving/waiting，绝不能被写成失能
            for (int i = 0; i < 5 && !ctx.terminated; i++) {
                engine.step();
                for (AgentOutput.AgentFrame f : ctx.agentModule.collectOutput().frames) {
                    assertFalse("incapacitated".equals(f.state), "停令不得制造失能: " + f.agentId);
                }
            }

            // 步数用完后自动恢复，不需要第二次交互
            Map<String, int[]> frozen = cells(ctx);
            for (int i = 0; i < 15 && !ctx.terminated; i++) {
                engine.step();
            }
            int resumed = movedSince(frozen, cells(ctx));
            assertTrue(resumed > 0, "停令用尽后应自行恢复移动，15 步内零移动（在场 "
                    + frozen.size() + " 人）");
            engine.finalizeRun();
        }
    }

    @Test
    @DisplayName("AC-25-06: 占空比按人步结算——总量减少，错相只改分布")
    void dutyCycleByPersonStep() throws Exception {
        int[] base = perStepMoved(0, 0, 0, 0);
        int[] dutySame = perStepMoved(1, 0, 5, 0);
        int[] dutyStag = perStepMoved(1, 0, 5, 1);

        int baseSum = sum(base);
        int sameSum = sum(dutySame);
        int stagSum = sum(dutyStag);

        assertTrue(baseSum > 0, "基线必须有移动");
        assertTrue(sameSum < baseSum, "每 5 人步停 1 步应减少总移动: " + sameSum + " vs " + baseSum);

        double ratio = sameSum / (double) baseSum;
        assertTrue(ratio > 0.55 && ratio < 0.95,
                "停 20% 人步，移动量应下降一档而不是归零，实际比值 " + ratio);

        double gap = Math.abs(stagSum - sameSum) / (double) baseSum;
        assertTrue(gap < 0.25,
                "错相只改分布不改总量：" + stagSum + " vs " + sameSum + "（差 " + gap + "）");

        // 相位：同相是"每 5 步一起停 1 步"，错相是"每步都停掉 1/5 的人"——
        // 后者的逐步移动人数波动必然更小，这就是错峰本身。
        double sameSd = stdDev(dutySame);
        double stagSd = stdDev(dutyStag);
        assertTrue(stagSd < sameSd,
                "错相应削减逐步波动：错相 σ=" + stagSd + " 同相 σ=" + sameSd);
    }

    private int[] perStepMoved(int steps, int scope, int period, int stagger) throws Exception {
        ScenarioConfig cfg = new ConfigLoader().load(TestFixtures.scenario(SCENARIO));
        String tag = "hold-" + steps + "-" + scope + "-" + period + "-" + stagger;
        try (SimContext ctx = com.masonfire.app.Bootstrap.create(cfg, tmp.resolve("out"), tag, tmp.resolve("logs"))) {
            SimEngine engine = new SimEngine(ctx);
            engine.init();
            if (steps > 0) {
                ctx.orderHoldSteps = steps;
                ctx.orderHoldScope = scope;
                ctx.orderHoldPeriod = period;
                ctx.orderHoldStagger = stagger;
                ctx.orderHoldStep = 0;
                ctx.orderHoldVersion++;
            }
            Map<String, int[]> prev = cells(ctx);
            int[] moved = new int[STEPS];
            int n = 0;
            for (int i = 0; i < STEPS && !ctx.terminated; i++) {
                engine.step();
                Map<String, int[]> cur = cells(ctx);
                moved[n++] = movedSince(prev, cur);
                prev = cur;
            }
            engine.finalizeRun();
            return java.util.Arrays.copyOf(moved, n);
        }
    }

    private static int sum(int[] a) {
        int s = 0;
        for (int v : a) {
            s += v;
        }
        return s;
    }

    private static double stdDev(int[] a) {
        if (a.length == 0) {
            return 0.0;
        }
        double mean = sum(a) / (double) a.length;
        double acc = 0.0;
        for (int v : a) {
            acc += (v - mean) * (v - mean);
        }
        return Math.sqrt(acc / a.length);
    }

    private static int movedSince(Map<String, int[]> prev, Map<String, int[]> cur) {
        int moved = 0;
        for (Map.Entry<String, int[]> e : cur.entrySet()) {
            int[] p = prev.get(e.getKey());
            if (p != null && (p[0] != e.getValue()[0] || p[1] != e.getValue()[1])) {
                moved++;
            }
        }
        return moved;
    }

    private static Map<String, int[]> cells(SimContext ctx) {
        Map<String, int[]> m = new HashMap<String, int[]>();
        for (AgentOutput.AgentFrame f : ctx.agentModule.collectOutput().frames) {
            m.put(f.agentId, new int[]{f.cell[0], f.cell[1]});
        }
        return m;
    }
}
