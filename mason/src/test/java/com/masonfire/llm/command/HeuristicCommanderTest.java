package com.masonfire.llm.command;

import com.masonfire.llm.advice.Advice;
import com.masonfire.llm.digest.StateDigest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * V1.3 M4 启发式规则基线单测（纯函数，合成摘要卡，不需要仿真/网络）。
 *
 * <p>为什么要测：规则臂是三臂对照的「不靠模型能做到多少」的下界，它的阈值、防重复、冷却
 * 都是硬编码常量，行为必须可逐条复现，否则实验里「LLM 比规则好/差」的结论就不可信。
 */
class HeuristicCommanderTest {

    /** 两个等宽出口的合成摘要：exit-west=index 0，exit-east=index 1。 */
    private static StateDigest digest(int step, boolean terminated, int active, int maxCellOcc,
                                      int westAssigned, int eastAssigned,
                                      int gExit, int gExit2, double gQuota, int holdSteps) {
        List<StateDigest.ExitStat> exits = new ArrayList<StateDigest.ExitStat>();
        exits.add(new StateDigest.ExitStat("exit-west", 0, 1.6, westAssigned, 0, 0.4));
        exits.add(new StateDigest.ExitStat("exit-east", 1, 1.6, eastAssigned, 0, 0.4));
        StateDigest.Interventions iv = new StateDigest.Interventions(
                gExit, gExit2, gQuota, 0, holdSteps, 0, 0, 0, 0, -1.0);
        return new StateDigest(step, step * 0.1, 0.1, terminated, "coordinated",
                40, active, 0, 0, 0, 0.0, 0,
                0.0, 0.0, 0.0, 0.0,
                exits, 50, 2, 2, 1,
                maxCellOcc, maxCellOcc >= 3 ? 1 : 0, Collections.<StateDigest.HotCell>emptyList(),
                iv, StateDigest.Trends.NONE, Collections.<StateDigest.Event>emptyList());
    }

    private static StateDigest balanced(int step, int active) {
        // 均衡分流、无停令、无拥堵：两条规则都不应触发
        return digest(step, false, active, 1, active / 2, active - active / 2, -1, -1, 0.0, 0);
    }

    @Test
    @DisplayName("H1 负载失衡：exit-west 承担 13/20（65%）→ 下发 guidance 主 exit-east、分流 exit-west、quota 0.5")
    void h1FiresOnImbalance() {
        HeuristicCommander h = new HeuristicCommander();
        List<Advice.Suggestion> out = h.decide(digest(100, false, 20, 1, 13, 7, -1, -1, 0.0, 0));
        assertEquals(1, out.size(), "只应触发 H1，不应夹杂 H2");
        Advice.Suggestion s = out.get(0);
        assertEquals("guidance", s.action);
        assertEquals("exit-east", s.param("exitId"), "主出口应为较轻载的 exit-east");
        assertEquals("exit-west", s.param("exitId2"), "分流出口应为较拥堵的 exit-west");
        assertEquals("0.5", s.param("quota"));
        assertTrue(s.why.contains("exit-west") && s.why.contains("65%"), "why 应写明依据数字: " + s.why);
        assertTrue(s.confidence > 0 && s.confidence <= 1);
    }

    @Test
    @DisplayName("H1 阈值：负荷均衡 / 在场太少 / 占比够但差值不足 4 → 不触发")
    void h1Thresholds() {
        HeuristicCommander h = new HeuristicCommander();
        assertTrue(h.decide(balanced(50, 20)).isEmpty(), "10/10 均衡不应触发");
        assertTrue(h.decide(digest(50, false, 4, 1, 4, 0, -1, -1, 0.0, 0)).isEmpty(), "在场 <6 不触发");
        // 占比 7/11=63.6%（≥62%）但差值仅 3（<4）
        assertTrue(h.decide(digest(50, false, 11, 1, 7, 4, -1, -1, 0.0, 0)).isEmpty(), "差值不足 4 不触发");
        assertTrue(h.decide(digest(50, true, 20, 1, 13, 7, -1, -1, 0.0, 0)).isEmpty(), "已终止不触发");
    }

    @Test
    @DisplayName("H1 防重复：同一条指引已生效时不再下发")
    void h1NoDuplicateWhenAlreadyActive() {
        HeuristicCommander h = new HeuristicCommander();
        // 摘要显示已生效：主 exit-east(1)、分流 exit-west(0)、quota 0.5
        assertTrue(h.decide(digest(100, false, 20, 1, 13, 7, 1, 0, 0.5, 0)).isEmpty());
        // 但指引方向相反（主 exit-west）时，仍应改回正确方向
        List<Advice.Suggestion> out = h.decide(digest(100, false, 20, 1, 13, 7, 0, -1, 0.0, 0));
        assertEquals(1, out.size());
        assertEquals("exit-east", out.get(0).param("exitId"));
    }

    @Test
    @DisplayName("H1 冷却：触发一次后 30 步内不再重复下发，满 30 步后可再次触发")
    void h1Cooldown() {
        HeuristicCommander h = new HeuristicCommander();
        assertEquals(1, h.decide(digest(100, false, 20, 1, 13, 7, -1, -1, 0.0, 0)).size());
        assertTrue(h.decide(digest(110, false, 20, 1, 13, 7, -1, -1, 0.0, 0)).isEmpty(), "第 110 步仍在冷却");
        assertTrue(h.decide(digest(129, false, 20, 1, 13, 7, -1, -1, 0.0, 0)).isEmpty(), "第 129 步仍在冷却");
        assertEquals(1, h.decide(digest(130, false, 20, 1, 13, 7, -1, -1, 0.0, 0)).size(), "满 30 步应可再触发");
    }

    @Test
    @DisplayName("H2 拥堵停令：单格占用 ≥4 且无生效停令 → hold steps=6 scope=all；已有停令则不叠加")
    void h2Hold() {
        HeuristicCommander h = new HeuristicCommander();
        List<Advice.Suggestion> out = h.decide(digest(20, false, 12, 4, 6, 6, -1, -1, 0.0, 0));
        assertEquals(1, out.size());
        assertEquals("hold", out.get(0).action);
        assertEquals("6", out.get(0).param("steps"));
        assertEquals("all", out.get(0).param("scope"));

        HeuristicCommander h2 = new HeuristicCommander();
        assertTrue(h2.decide(digest(20, false, 12, 4, 6, 6, -1, -1, 0.0, 3)).isEmpty(), "已有停令生效不叠加");
        assertTrue(h2.decide(digest(20, false, 12, 3, 6, 6, -1, -1, 0.0, 0)).isEmpty(), "单格 ≤3 不触发");
        assertTrue(h2.decide(digest(20, false, 3, 5, 2, 1, -1, -1, 0.0, 0)).isEmpty(), "在场 <4 不触发");
    }

    @Test
    @DisplayName("reset 清空冷却；同输入序列两个实例输出完全一致（确定性）")
    void resetAndDeterminism() {
        HeuristicCommander a = new HeuristicCommander();
        HeuristicCommander b = new HeuristicCommander();
        StateDigest d1 = digest(100, false, 20, 4, 13, 7, -1, -1, 0.0, 0);
        StateDigest d2 = digest(125, false, 20, 4, 13, 7, -1, -1, 0.0, 0);
        List<Advice.Suggestion> ra = a.decide(d1);
        List<Advice.Suggestion> rb = b.decide(d1);
        assertEquals(2, ra.size(), "H1 与 H2 同时满足时应给出两条动作");
        assertEquals(ra.size(), rb.size());
        for (int i = 0; i < ra.size(); i++) {
            assertEquals(ra.get(i).action, rb.get(i).action);
            assertEquals(ra.get(i).params, rb.get(i).params);
        }
        List<Advice.Suggestion> second = a.decide(d2);
        assertEquals(1, second.size(), "第 125 步：H2 已过冷却（20 步）可再触发，H1 仍在 30 步冷却内");
        assertEquals("hold", second.get(0).action);
        a.reset();
        assertEquals(2, a.decide(d1).size(), "reset 后冷却清空，d1 应重新给出两条");
    }
}