package com.masonfire.llm.command;

import com.masonfire.llm.advice.Advice;
import com.masonfire.llm.digest.StateDigest;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 启发式规则基线（V1.3 M4 三臂对照的「规则」臂）。
 *
 * <p>为什么需要它：只有「无指挥 vs LLM」两臂时，任何差异都可能来自「有没有外部干预」而不是
 * 「LLM 的判断力」。加一组**不需要模型**的规则指挥，才能回答真正的问题：
 * 一个简单的、写死的重平衡/泄压规则能做到多少？LLM 比它多出来的部分才算「智能」的贡献。
 *
 * <p>规则刻意保持少而可解释（只有两条，全部只读摘要卡）：
 * <ol>
 *   <li><b>H1 负载失衡分流</b>：在场 ≥6 人且单出口承担 ≥62% 的分流、且比最闲出口多 ≥4 人时，
 *       下发 guidance：主出口=最闲出口、分流出口=最忙出口、quota=0.5（把一半人导向轻载出口）。
 *       若摘要里已有一条完全相同的指引则不重复下发；两次下发之间至少间隔 30 步（防止被信任阈值否决后空转）。</li>
 *   <li><b>H2 拥堵停令</b>：单格最大占用 ≥4 人且当前没有生效的停令时，下发一次性就地停令
 *       hold steps=6 scope=all（给瓶颈格泄压）；两次下发之间至少间隔 20 步。</li>
 * </ol>
 *
 * <p>确定性：所有判断只依赖摘要卡里的数字与自身状态，同一输入序列必得同一动作序列。
 */
public final class HeuristicCommander {

    static final int MIN_ACTIVE_FOR_GUIDANCE = 6;
    static final double IMBALANCE_SHARE = 0.62;
    static final int MIN_GAP_FOR_GUIDANCE = 4;
    static final int CROWDED_OCCUPANCY = 4;
    static final int HOLD_STEPS = 6;
    static final int MIN_ACTIVE_FOR_HOLD = 4;
    static final int GUIDANCE_COOLDOWN_STEPS = 30;
    static final int HOLD_COOLDOWN_STEPS = 20;

    private int lastGuidanceStep = Integer.MIN_VALUE / 4;
    private int lastHoldStep = Integer.MIN_VALUE / 4;

    /** 重置冷却状态（换场景/重新加载时调用）。 */
    public void reset() {
        lastGuidanceStep = Integer.MIN_VALUE / 4;
        lastHoldStep = Integer.MIN_VALUE / 4;
    }

    /** 对一个摘要卡做一次决策；返回 0..2 条建议（空表示不干预）。 */
    public List<Advice.Suggestion> decide(StateDigest d) {
        List<Advice.Suggestion> out = new ArrayList<Advice.Suggestion>();
        if (d == null || d.terminated) {
            return out;
        }
        maybeGuidance(d, out);
        maybeHold(d, out);
        return out;
    }

    private void maybeGuidance(StateDigest d, List<Advice.Suggestion> out) {
        if (d.active < MIN_ACTIVE_FOR_GUIDANCE || d.exits == null || d.exits.size() < 2) {
            return;
        }
        int total = 0;
        StateDigest.ExitStat busiest = null;
        StateDigest.ExitStat lightest = null;
        for (StateDigest.ExitStat e : d.exits) {
            if (e == null || e.width <= 0) {
                continue;
            }
            total += e.assignedActive;
            if (busiest == null || e.assignedActive > busiest.assignedActive) {
                busiest = e;
            }
            if (lightest == null || e.assignedActive < lightest.assignedActive) {
                lightest = e;
            }
        }
        if (busiest == null || lightest == null || busiest == lightest || total < MIN_ACTIVE_FOR_GUIDANCE) {
            return;
        }
        double share = (double) busiest.assignedActive / (double) total;
        if (share < IMBALANCE_SHARE) {
            return;
        }
        if (busiest.assignedActive - lightest.assignedActive < MIN_GAP_FOR_GUIDANCE) {
            return;
        }
        StateDigest.Interventions iv = d.interventions;
        if (iv != null
                && iv.guidanceExit == lightest.index
                && iv.guidanceExit2 == busiest.index
                && Math.abs(iv.guidanceQuota - 0.5) < 1e-6) {
            return; // 目标指引已生效，不重复下发
        }
        if (d.step - lastGuidanceStep < GUIDANCE_COOLDOWN_STEPS) {
            return;
        }
        Map<String, String> p = new LinkedHashMap<String, String>();
        p.put("exitId", lightest.id);
        p.put("exitId2", busiest.id);
        p.put("quota", "0.5");
        lastGuidanceStep = d.step;
        out.add(new Advice.Suggestion("guidance", p,
                "出口 " + busiest.id + " 承担 " + busiest.assignedActive + "/" + total + "（"
                        + Math.round(share * 100.0) + "%）在场分流，" + lightest.id + " 仅 "
                        + lightest.assignedActive + " 人：下发 50/50 分流（主 " + lightest.id + "）",
                "把一半人导向轻载出口 " + lightest.id + "，削峰排队、缩短总疏散时间", 0.6));
    }

    private void maybeHold(StateDigest d, List<Advice.Suggestion> out) {
        if (d.maxCellOccupancy < CROWDED_OCCUPANCY || d.active < MIN_ACTIVE_FOR_HOLD) {
            return;
        }
        StateDigest.Interventions iv = d.interventions;
        if (iv != null && iv.orderHoldSteps > 0) {
            return; // 已有停令在生效，不叠加
        }
        if (d.step - lastHoldStep < HOLD_COOLDOWN_STEPS) {
            return;
        }
        Map<String, String> p = new LinkedHashMap<String, String>();
        p.put("steps", String.valueOf(HOLD_STEPS));
        p.put("scope", "all");
        lastHoldStep = d.step;
        out.add(new Advice.Suggestion("hold", p,
                "单格最大占用 " + d.maxCellOccupancy + " 人（≥" + CROWDED_OCCUPANCY + "）、拥挤格 "
                        + d.crowdedCells + " 个：全员就地停 " + HOLD_STEPS + " 步给瓶颈格泄压",
                "降低瓶颈格瞬时密度，减少推挤造成的失能与停滞", 0.5));
    }
}