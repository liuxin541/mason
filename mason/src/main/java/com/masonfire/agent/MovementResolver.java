package com.masonfire.agent;

import com.masonfire.grid.Grid2D;

/**
 * PRD-PROD v2.6 §6.2.1（整数毫 cell 累加器）+ §6.2.4（ID 字典序串行移动）。
 *
 * <p>Phase 3a 范围内：
 * <ul>
 *   <li>累加器用 int 毫 cell，禁止浮点累加；</li>
 *   <li>舍入用 {@link Math#rint}（half-even）；</li>
 *   <li>单步最多移动 {@code behavior.maxCellsPerStep} cell，超出截断；</li>
 *   <li>目标 cell 不可通行/容量满 → 不扣累加器，状态转 waiting；</li>
 *   <li>到达出口 cell → 状态转 evacuated，记录 evacuationStep；</li>
 *   <li>按 agent 序号（=agentId 字典序）串行处理，占位计数即时更新。</li>
 * </ul>
 *
 * <p>Phase 3a 暂不接入：侧向绕行（§6.2.6）、避烟 L2（§6.2.2）、出口选择评分（§6.2 规则 8）。
 * 这些由 3b/3c 在 facing 决策点上扩展。当前 facing 由调用方在 init 时设定。
 */
public final class MovementResolver {

    private final Grid2D grid;
    private final AgentRecords records;
    private final int cellCapacity;
    private final int maxCellsPerStep;
    private final int baseSpeedMilli;
    private final double smokeSpeedPenalty;

    public MovementResolver(Grid2D grid,
                            AgentRecords records,
                            int cellCapacity,
                            int maxCellsPerStep,
                            double baseSpeedCellPerSec,
                            double smokeSpeedPenalty) {
        this.grid = grid;
        this.records = records;
        this.cellCapacity = cellCapacity;
        this.maxCellsPerStep = maxCellsPerStep;
        this.baseSpeedMilli = (int) Math.rint(baseSpeedCellPerSec * 1000.0);
        this.smokeSpeedPenalty = smokeSpeedPenalty;
    }

    /**
     * 执行一步移动阶段（§6.2.7 第 6 步）。
     *
     * @param currentSmoke  每 cell 当前烟气浓度（从 SmokeModel 读，[cellIndex]）
     * @param smokeAvoidThreshold  避烟阈值（Phase 3a 仅用于速度惩罚，不触发绕行）
     * @param step           当前仿真步
     * @param dt             步长（s）
     */
    public void resolve(double[] currentSmoke, double smokeAvoidThreshold, int step, double dt) {
        int n = records.count;
        for (int i = 0; i < n; i++) {
            AgentState st = records.state(i);
            if (!st.isActive()) {
                continue;
            }

            int cellIdx = records.cellIndex[i];
            double smokeHere = (currentSmoke != null) ? currentSmoke[cellIdx] : 0.0;
            double smokeRatio = Math.min(1.0, smokeHere / Math.max(1e-9, smokeAvoidThreshold));
            int effectiveMilli = (int) Math.rint(baseSpeedMilli * (1.0 - smokeSpeedPenalty * smokeRatio));

            records.moveAccumulatorMilli[i] += (int) Math.rint(effectiveMilli * dt);

            int movedThisStep = 0;
            boolean blocked = false;
            while (records.moveAccumulatorMilli[i] >= 1000 && movedThisStep < maxCellsPerStep) {
                int facing = records.facing[i] & 7;
                int[] delta = deltaFromFacing(facing);
                int curX = grid.ix(cellIdx);
                int curY = grid.iy(cellIdx);
                int nextX = curX + delta[0];
                int nextY = curY + delta[1];

                boolean canMove = grid.inBounds(nextX, nextY)
                        && grid.isPassable(grid.index(nextX, nextY))
                        && records.occupancy(grid.index(nextX, nextY)) < cellCapacity;

                if (!canMove) {
                    blocked = true;
                    break;
                }

                int nextIdx = grid.index(nextX, nextY);
                records.moveAgent(i, cellIdx, nextIdx);
                records.moveAccumulatorMilli[i] -= 1000;
                cellIdx = nextIdx;
                movedThisStep++;

                if (grid.cellTypeAt(nextIdx) == Grid2D.EXIT) {
                    records.setState(i, AgentState.EVACUATED);
                    records.evacuationStep[i] = step;
                    break;
                }
            }

            if (records.state(i).isTerminal()) {
                records.waitingStreak[i] = 0;
                records.stuckCounter[i] = 0;
            } else if (blocked) {
                records.setState(i, AgentState.WAITING);
                records.waitingStreak[i]++;
                if (cellIdx == records.cellIndex[i]) {
                    records.stuckCounter[i]++;
                } else {
                    records.stuckCounter[i] = 0;
                }
            } else if (movedThisStep > 0) {
                records.setState(i, AgentState.MOVING);
                records.waitingStreak[i] = 0;
                records.stuckCounter[i] = 0;
            }
        }
    }

    private static int[] deltaFromFacing(int facing) {
        int dx, dy;
        switch (facing) {
            case 0: dx = 0; dy = -1; break;
            case 1: dx = 1; dy = -1; break;
            case 2: dx = 1; dy = 0;  break;
            case 3: dx = 1; dy = 1;  break;
            case 4: dx = 0; dy = 1;  break;
            case 5: dx = -1; dy = 1; break;
            case 6: dx = -1; dy = 0; break;
            case 7: dx = -1; dy = -1; break;
            default: throw new IllegalStateException("bad facing " + facing);
        }
        return new int[]{dx, dy};
    }
}
