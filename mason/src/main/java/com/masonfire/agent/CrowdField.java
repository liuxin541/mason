package com.masonfire.agent;

import com.masonfire.grid.Grid2D;

/**
 * PRD-PROD v2.6 §6.2 规则 8 拥堵项 C(e)（Phase 3c 完善版）。
 *
 * <p>对每个出口 e，按 {@link FlowField#settleOrder()} 拓扑序扫描，预算从 cell 沿路径
 * 到出口的平均密度：
 * <pre>
 *   pathCrowd[e][exitCell] = 0
 *   pathCrowd[e][cell]     = (pathCrowd[e][next] * pathLen[e][next] + density[cell])
 *                            / (pathLen[e][next] + 1)
 *   pathLen[e][cell]       = pathLen[e][next] + 1
 * </pre>
 *
 * <p>每步 update(occupancy) 后调用 {@link #rebuildPaths(FlowFieldSet)} 刷新。
 * 内存 E×n float + E×n int；500×500×20 ≈ 20MB，在 agentMemoryBudgetMB 内。
 */
public final class CrowdField {

    private final Grid2D grid;
    private final int cellCapacity;
    private final float[] density;
    private float[][] pathCrowd;
    private int[][] pathLen;

    public CrowdField(Grid2D grid, int cellCapacity) {
        this.grid = grid;
        this.cellCapacity = cellCapacity;
        this.density = new float[grid.size()];
    }

    /** 每步根据 occupancyByCell 重算当前 cell 密度。 */
    public void update(int[] occupancyByCell) {
        for (int i = 0; i < density.length; i++) {
            density[i] = Math.min(1.0f, (float) occupancyByCell[i] / Math.max(1, cellCapacity));
        }
    }

    /** 流场重算后调用：预算每个出口的路径平均密度表。 */
    public void rebuildPaths(FlowFieldSet set) {
        int e = set.exitCount();
        int n = grid.size();
        this.pathCrowd = new float[e][n];
        this.pathLen = new int[e][n];
        int nx = grid.nx();
        final int[] off = {-nx, 1, nx, -1};

        for (int x = 0; x < e; x++) {
            FlowField ff = set.field(x);
            int[] order = ff.settleOrder();
            short[] dir = ff.dirArray();
            float[] pc = pathCrowd[x];
            int[] pl = pathLen[x];
            for (int k = 0; k < order.length; k++) {
                int cell = order[k];
                int d = dir[cell];
                if (d == -2) {
                    pc[cell] = 0.0f;
                    pl[cell] = 0;
                    continue;
                }
                if (d < 0) {
                    pc[cell] = 0.0f;
                    pl[cell] = 0;
                    continue;
                }
                int next = cell + off[d >> 1];
                // next 更早结算，pl[next] 已算好
                int lenNext = pl[next];
                pc[cell] = (pc[next] * lenNext + density[cell]) / (lenNext + 1);
                pl[cell] = lenNext + 1;
            }
        }
    }

    /** 当前 cell 密度（保留接口）。 */
    public float densityAt(int cell) {
        return density[cell];
    }

    /** 沿出口 e 路径的平均拥堵密度（0..1）；不可达返回 0。 */
    public float pathCrowdAt(int exitIndex, int cell) {
        if (pathCrowd == null || exitIndex < 0 || exitIndex >= pathCrowd.length) {
            return 0.0f;
        }
        return pathCrowd[exitIndex][cell];
    }
}
