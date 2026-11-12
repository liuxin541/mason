package com.masonfire.agent;

import com.masonfire.grid.Direction;
import com.masonfire.grid.Grid2D;

/**
 * PRD-PROD v2.6 §6.2.6 七方向侧向绕行（Phase 3b）。
 *
 * <p>候选方向固定优先级：左前 &gt; 右前 &gt; 左 &gt; 右 &gt; 左后 &gt; 右后 &gt; 后。
 * 第一个满足「可通行 + 烟气 ≤ 阈值 + 容量未满」的方向被选中；都不可用返回 -1。
 */
public final class LateralAvoider {

    private final Grid2D grid;
    private final int cellCapacity;
    private int[] perCellCap;

    public LateralAvoider(Grid2D grid, int cellCapacity) {
        this(grid, cellCapacity, null);
    }

    public LateralAvoider(Grid2D grid, int cellCapacity, int[] perCellCap) {
        this.grid = grid;
        this.cellCapacity = cellCapacity;
        this.perCellCap = perCellCap;
    }

    /** FR-14：动态出口变更后刷新 per-cell 容量映射。 */
    void updatePerCellCapacity(int[] caps) {
        this.perCellCap = caps;
    }

    private int capAt(int cell) {
        if (perCellCap != null && perCellCap[cell] > 0) return perCellCap[cell];
        return cellCapacity;
    }

    /**
     * 尝试侧向绕行。
     *
     * @param agentCell        当前 cell index
     * @param facing           当前朝向（方向码 0..7）
     * @param smoke            当前烟气场（可空表示无烟）
     * @param smokeAvoidThreshold 避烟阈值
     * @param occupancyByCell  每 cell 占位计数
     * @return 选中的方向码；无可用方向返回 -1
     */
    public int tryAvoid(int agentCell, int facing,
                        double[] smoke, double smokeAvoidThreshold,
                        int[] occupancyByCell) {
        int[] candidates = Direction.lateralCandidates(facing);
        int cx = grid.ix(agentCell);
        int cy = grid.iy(agentCell);

        for (int d : candidates) {
            int nx = cx + Direction.dx(d);
            int ny = cy + Direction.dy(d);
            if (!grid.inBounds(nx, ny)) continue;
            int idx = grid.index(nx, ny);
            if (!grid.isPassable(idx)) continue;
            if (smoke != null && smoke[idx] > smokeAvoidThreshold) continue;
            if (occupancyByCell[idx] >= capAt(idx)) continue;
            return d;
        }
        return -1;
    }
}
