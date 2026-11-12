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
        int e = set.exitCount();
        if (e == 0) return -1;

        float maxCost = 1.0f;
        for (int i = 0; i < e; i++) {
            float c = set.field(i).costAt(cellIdx);
            if (c != FlowField.INF && c > maxCost) {
                maxCost = c;
            }
        }

        double crowdHere = (crowd != null) ? crowd.densityAt(cellIdx) : 0.0;

        int bestIdx = -1;
        double bestCost = Double.POSITIVE_INFINITY;

        for (int i = 0; i < e; i++) {
            FlowField ff = set.field(i);
            if (!ff.isReachable(cellIdx)) continue;
            float rawFlow = ff.costAt(cellIdx);
            float rawDose = set.dose(i).doseAt(cellIdx);
            if (Float.isNaN(rawDose)) continue;

            double f = rawFlow / maxCost;
            double s = Math.min(1.0, (rawDose * dtCell) / Math.max(1e-9, incapacitationDose));
            double c = crowdHere; // 3c 简化：所有出口共享当前 cell 密度
            double cost = alpha * f + beta * s + gamma * c;

            if (bestIdx < 0 || cost < bestCost - epsilon) {
                bestCost = cost;
                bestIdx = i;
            } else if (Math.abs(cost - bestCost) < epsilon && i < bestIdx) {
                bestCost = cost;
                bestIdx = i;
            }
        }
        return bestIdx;
    }
}
