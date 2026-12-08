package com.masonfire.agent;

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
}
