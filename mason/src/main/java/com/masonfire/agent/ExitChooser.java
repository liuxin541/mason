package com.masonfire.agent;

/**
 * PRD-PROD v2.6 §6.2 规则 8 出口选择加权评分（Phase 3b）。
 *
 * <pre>
 *   F(e) = rawFlowCost(e) / max(1, max_{e'} rawFlowCost(e'))     // 0..1
 *   S(e) = min(1, rawSmokeExposure(e) / incapacitationSmokeDose) // 0..1
 *   C(e) = rawCrowdDensity(e)                                    // 0..1
 *   cost(e) = α·F(e) + β·S(e) + γ·C(e)
 * </pre>
 *
 * <p>Phase 3b 范围：F/S 两项可计算；C(e) 暂用 0（拥堵密度回溯在 3c 完善）。
 * 相等判定用 {@code exitCostEpsilon}，tie-break 按 exitIndex 升序（对应 exitId 字典序）。
 */
public final class ExitChooser {

    private final double alpha;
    private final double beta;
    private final double gamma;
    private final double epsilon;
    private final double incapacitationDose;
    private final double dtCell;

    public ExitChooser(double alpha, double beta, double gamma,
                       double epsilon, double incapacitationDose, double dtCell) {
        this.alpha = alpha;
        this.beta = beta;
        this.gamma = gamma;
        this.epsilon = epsilon;
        this.incapacitationDose = incapacitationDose;
        this.dtCell = dtCell;
    }

    /**
     * 为 agent 在 cellIdx 处选择出口。
     *
     * @return 选定的 exitIndex；全部不可达返回 -1
     */
    public int choose(FlowFieldSet set, int cellIdx) {
        int e = set.exitCount();
        if (e == 0) return -1;

        // 第一遍：找 maxCost（归一化分母）
        float maxCost = 1.0f;
        for (int i = 0; i < e; i++) {
            float c = set.field(i).costAt(cellIdx);
            if (c != FlowField.INF && c > maxCost) {
                maxCost = c;
            }
        }

        int bestIdx = -1;
        double bestCost = Double.POSITIVE_INFINITY;

        for (int i = 0; i < e; i++) {
            FlowField ff = set.field(i);
            if (!ff.isReachable(cellIdx)) {
                continue;
            }
            float rawFlow = ff.costAt(cellIdx);
            float rawDose = set.dose(i).doseAt(cellIdx);
            if (Float.isNaN(rawDose)) {
                continue;
            }

            double f = rawFlow / maxCost;
            double s = Math.min(1.0, (rawDose * dtCell) / Math.max(1e-9, incapacitationDose));
            double c = 0.0; // 3c 完善拥堵回溯
            double cost = alpha * f + beta * s + gamma * c;

            if (bestIdx < 0 || cost < bestCost - epsilon) {
                bestCost = cost;
                bestIdx = i;
            } else if (Math.abs(cost - bestCost) < epsilon && i < bestIdx) {
                // tie-break：exitIndex 升序（对应 exitId 字典序）
                bestCost = cost;
                bestIdx = i;
            }
        }
        return bestIdx;
    }
}
