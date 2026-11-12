package com.masonfire.agent;

/**
 * PRD-PROD v2.6 §6.2 规则 8 拥堵项 C(e)（Phase 3c）。
 *
 * <p>简化实现：用当前 cell 的 occupancy/cellCapacity 作为拥堵密度（0..1）。
 * 完整的「沿出口路径平均拥堵」需 O(path length) 逐 agent 回溯，3c 先用当前 cell 近似，
 * 后续可预算一张全场拥堵场（沿 settleOrder 扩散）。
 */
public final class CrowdField {

    private final int cellCapacity;
    private final float[] density;

    public CrowdField(int n, int cellCapacity) {
        this.cellCapacity = cellCapacity;
        this.density = new float[n];
    }

    /** 每步根据 occupancyByCell 重算密度。 */
    public void update(int[] occupancyByCell) {
        for (int i = 0; i < density.length; i++) {
            density[i] = Math.min(1.0f, (float) occupancyByCell[i] / Math.max(1, cellCapacity));
        }
    }

    public float densityAt(int cell) {
        return density[cell];
    }
}
