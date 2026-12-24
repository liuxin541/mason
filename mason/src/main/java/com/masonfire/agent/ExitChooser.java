package com.masonfire.agent;

import com.masonfire.field.FlowField;
import com.masonfire.field.FlowFieldSet;

/**
 * PRD-PROD v2.6 §6.2 规则 8 出口选择加权评分（Phase 3c）。
 *
 * <pre>
 *   F(e) = rawFlowCost(e) / max(1, max_{e'} rawFlowCost(e'))     // 0..1
 *   S(e) = min(1, rawSmokeExposure(e) / incapacitationSmokeDose) // 0..1
 *   C(e) = crowdDensity(cell)                                     // 0..1（3c 简化：当前 cell）
 *   cost(e) = α·F(e) + β·S(e) + γ·C(e)
 * </pre>
 *
 * <p>相等判定用 {@code exitCostEpsilon}，tie-break 按 exitIndex 升序（对应 exitId 字典序）。
 */
public final class ExitChooser {

    private final double alpha;
    private final double beta;
    private final double gamma;
    private final double epsilon;
    private final double incapacitationDose;
    private final double dtCell;
    private CrowdField crowd;

    public ExitChooser(double alpha, double beta, double gamma,
                       double epsilon, double incapacitationDose, double dtCell) {
        this.alpha = alpha;
        this.beta = beta;
        this.gamma = gamma;
        this.epsilon = epsilon;
        this.incapacitationDose = incapacitationDose;
        this.dtCell = dtCell;
    }

    /** 注入拥堵场（每步更新后调用）。 */
    public void setCrowdField(CrowdField crowd) {
        this.crowd = crowd;
    }

    public int choose(FlowFieldSet set, int cellIdx) {
        return choose(set, cellIdx, -1, 0.0);
    }

    /**
     * 单个出口在当前 cell 的 F/S/C 评分，供外部比较「新旧两个口差多少」用。
     *
     * <p>归一化基准与 {@link #choose(FlowFieldSet, int, int, double)} 完全一致（全程 maxCost，
     * 即只在全局可见出口里取最大而不是候选集合内取最大），这样它算出来的差值与
     * {@code choose} 内部的排序是同一把尺子。不可达、剂量 NaN、下标越界一律返回
     * {@link Double#NaN}，调用方必须自己判 NaN——「算不出评分」不能被当成「评分很好」。
     *
     * @param set     出口流场集合
     * @param cellIdx 当前 cell 索引
     * @param exitIdx 出口序号
     * @return 该出口的评分；无法评分时 NaN
     */
    public double scoreOf(FlowFieldSet set, int cellIdx, int exitIdx) {
        if (set == null || exitIdx < 0 || exitIdx >= set.exitCount()) {
            return Double.NaN;
        }
        float maxCost = 1.0f;
        int e = set.exitCount();
        for (int i = 0; i < e; i++) {
            float c = set.field(i).costAt(cellIdx);
            if (c != FlowField.INF && c > maxCost) {
                maxCost = c;
            }
        }
        FlowField ff = set.field(exitIdx);
        if (!ff.isReachable(cellIdx)) {
            return Double.NaN;
        }
        float rawFlow = ff.costAt(cellIdx);
        float rawDose = set.dose(exitIdx).doseAt(cellIdx);
        if (Float.isNaN(rawDose)) {
            return Double.NaN;
        }
        double f = rawFlow / maxCost;
        double s = Math.min(1.0, (rawDose * dtCell) / Math.max(1e-9, incapacitationDose));
        double c = (crowd != null) ? crowd.pathCrowdAt(exitIdx, cellIdx) : 0.0;
        return alpha * f + beta * s + gamma * c;
    }

    /**
     * 带「偏好出口」的选择，供协同类模块注入集体信息（社会传播得到的出口）。
     *
     * <p>语义：先按 F/S/C 求出最优出口与最优评分；若 {@code preferredExit} 可用（可达且剂量有限）
     * 且其评分不高于「最优评分 + {@code margin}」，则采纳偏好出口；否则退回最优出口。
     * 评分公式、ε 判等与 tie-break 规则与 {@link #choose(FlowFieldSet, int)} 完全一致，
     * 因此 {@code preferredExit < 0} 时两者行为相同。
     *
     * @param preferredExit 偏好出口序号；负值或越界表示无偏好
     * @param margin        容忍阈值（评分单位，0 表示只有不劣于最优才采纳）
     */
    public int choose(FlowFieldSet set, int cellIdx, int preferredExit, double margin) {
        int e = set.exitCount();
        if (e == 0) return -1;

        float maxCost = 1.0f;
        for (int i = 0; i < e; i++) {
            float c = set.field(i).costAt(cellIdx);
            if (c != FlowField.INF && c > maxCost) {
                maxCost = c;
            }
        }

        int bestIdx = -1;
        double bestCost = Double.POSITIVE_INFINITY;
        double prefCost = Double.NaN;

        for (int i = 0; i < e; i++) {
            FlowField ff = set.field(i);
            if (!ff.isReachable(cellIdx)) continue;
            float rawFlow = ff.costAt(cellIdx);
            float rawDose = set.dose(i).doseAt(cellIdx);
            if (Float.isNaN(rawDose)) continue;

            double f = rawFlow / maxCost;
            double s = Math.min(1.0, (rawDose * dtCell) / Math.max(1e-9, incapacitationDose));
            double c = (crowd != null) ? crowd.pathCrowdAt(i, cellIdx) : 0.0;
            double cost = alpha * f + beta * s + gamma * c;
            if (i == preferredExit) {
                prefCost = cost;
            }

            if (bestIdx < 0 || cost < bestCost - epsilon) {
                bestCost = cost;
                bestIdx = i;
            } else if (Math.abs(cost - bestCost) < epsilon && i < bestIdx) {
                bestCost = cost;
                bestIdx = i;
            }
        }

        if (preferredExit >= 0 && !Double.isNaN(prefCost) && prefCost <= bestCost + margin) {
            return preferredExit;
        }
        return bestIdx;
    }

    /**
     * 带「候选出口位掩码」的选择：只在 {@code candidateMask} 允许的出口里比 F/S/C。
     *
     * <p>给非全知（部分可观测）模块用：智能体只应该在自己"知道/看得见"的出口里挑，
     * 而不是拿全局最短路径去做上帝视角比较。掩码为负（{@code < 0}）时退回
     * {@link #choose(FlowFieldSet, int, int, double)}，保证默认模块逐位不变。
     *
     * <p>归一化用的 {@code maxCost} 也在候选集合内取最大值——否则一个看不见的远出口
     * 会把 F 压小，让"能看见的近出口"看起来更差，等于变相给了全局信息。
     *
     * <p>候选集合全部不可达时（例如刚被烟封死），退回全局最优一次，避免智能体
     * 原地不动；这个退化由调用方计数，作为「摸黑」指标。
     */
    public int choose(FlowFieldSet set, int cellIdx, int preferredExit, double margin, int candidateMask) {
        if (candidateMask < 0) {
            return choose(set, cellIdx, preferredExit, margin);
        }
        int e = set.exitCount();
        if (e == 0) return -1;

        float maxCost = 1.0f;
        boolean anyReachable = false;
        for (int i = 0; i < e; i++) {
            if ((candidateMask & (1 << i)) == 0) continue;
            if (!set.field(i).isReachable(cellIdx)) continue;
            anyReachable = true;
            float c = set.field(i).costAt(cellIdx);
            if (c != FlowField.INF && c > maxCost) maxCost = c;
        }
        if (!anyReachable) {
            return choose(set, cellIdx, -1, 0.0);
        }

        int bestIdx = -1;
        double bestCost = Double.POSITIVE_INFINITY;
        double prefCost = Double.NaN;
        for (int i = 0; i < e; i++) {
            if ((candidateMask & (1 << i)) == 0) continue;
            FlowField ff = set.field(i);
            if (!ff.isReachable(cellIdx)) continue;
            float rawFlow = ff.costAt(cellIdx);
            float rawDose = set.dose(i).doseAt(cellIdx);
            if (Float.isNaN(rawDose)) continue;

            double f = rawFlow / maxCost;
            double s = Math.min(1.0, (rawDose * dtCell) / Math.max(1e-9, incapacitationDose));
            double c = (crowd != null) ? crowd.pathCrowdAt(i, cellIdx) : 0.0;
            double cost = alpha * f + beta * s + gamma * c;
            if (i == preferredExit) {
                prefCost = cost;
            }
            if (bestIdx < 0 || cost < bestCost - epsilon) {
                bestCost = cost;
                bestIdx = i;
            } else if (Math.abs(cost - bestCost) < epsilon && i < bestIdx) {
                bestCost = cost;
                bestIdx = i;
            }
        }

        if (preferredExit >= 0 && !Double.isNaN(prefCost) && prefCost <= bestCost + margin) {
            return preferredExit;
        }
        return (bestIdx >= 0) ? bestIdx : choose(set, cellIdx, -1, 0.0);
    }
}
