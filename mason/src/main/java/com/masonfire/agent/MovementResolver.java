package com.masonfire.agent;

import com.masonfire.grid.Grid2D;

/**
 * PRD-PROD v2.6 §6.2.1（整数毫 cell 累加器）+ §6.2.4（ID 字典序串行）+
 * §6.2.2 L2（每步避烟）+ §6.2.6（七方向侧向绕行）+ §6.2.3（stuck 判定）。
 *
 * <p>Phase 3b 范围：
 * <ul>
 *   <li>累加器用 int 毫 cell，half-even 舍入；</li>
 *   <li>单步最多移动 maxCellsPerStep；</li>
 *   <li>主方向 next cell 不可通行/容量满/烟气超阈值 → 尝试七方向侧向绕行；</li>
 *   <li>绕行成功则消耗一次移动机会、累加器照扣、facing 更新为新方向；</li>
 *   <li>全不可用 → waiting，累加器保留；</li>
 *   <li>stuckCounter ≥ stuckTimeout → state=STUCK（可恢复）。</li>
 * </ul>
 */
public final class MovementResolver {

    private final Grid2D grid;
    private final AgentRecords records;
    private final int cellCapacity;
    private int[] perCellCap; // V0.3b: 出口宽度覆盖，null=全局；FR-14 动态出口后可变
    private final int maxCellsPerStep;
    private final int baseSpeedMilli;
    private final double smokeSpeedPenalty;
    private final double smokeAvoidThreshold;
    private final int stuckTimeout;
    /** 侧向避让开关：可在运行中热改（策略零件多选），因此不是 final。 */
    private boolean lateralAvoidEnabled;
    private final LateralAvoider lateral;
    /** 出口通行模型；null = V1.0 行为（出口 cell 按容量占用，终态后永久占用）。 */
    private ExitFlowModel exitFlow;

    /** 运行中开关侧向避让（{@code mason.behavior.layers} 去掉 {@code lateral} 时置 false）。 */
    public void setLateralAvoidEnabled(boolean enabled) {
        this.lateralAvoidEnabled = enabled;
    }

    /** 打开出口通行模型（{@code -Dmason.exitflow.enabled} 生效时由模块注入）。 */
    public void setExitFlowModel(ExitFlowModel model) {
        this.exitFlow = model;
    }

    /** 当前是否启用出口通行约束（V1.1，供 manifest 自描述）。 */
    public boolean exitFlowActive() {
        return exitFlow != null;
    }

    public MovementResolver(Grid2D grid,
                            AgentRecords records,
                            int cellCapacity,
                            int maxCellsPerStep,
                            double baseSpeedCellPerSec,
                            double smokeSpeedPenalty,
                            double smokeAvoidThreshold,
                            int stuckTimeout,
                            boolean lateralAvoidEnabled) {
        this(grid, records, cellCapacity, null, maxCellsPerStep, baseSpeedCellPerSec,
             smokeSpeedPenalty, smokeAvoidThreshold, stuckTimeout, lateralAvoidEnabled);
    }

    public MovementResolver(Grid2D grid,
                            AgentRecords records,
                            int cellCapacity,
                            int[] perCellCap,
                            int maxCellsPerStep,
                            double baseSpeedCellPerSec,
                            double smokeSpeedPenalty,
                            double smokeAvoidThreshold,
                            int stuckTimeout,
                            boolean lateralAvoidEnabled) {
        this.grid = grid;
        this.records = records;
        this.cellCapacity = cellCapacity;
        this.perCellCap = perCellCap;
        this.maxCellsPerStep = maxCellsPerStep;
        this.baseSpeedMilli = (int) Math.rint(baseSpeedCellPerSec * 1000.0);
        this.smokeSpeedPenalty = smokeSpeedPenalty;
        this.smokeAvoidThreshold = smokeAvoidThreshold;
        this.stuckTimeout = stuckTimeout;
        this.lateralAvoidEnabled = lateralAvoidEnabled;
        this.lateral = new LateralAvoider(grid, cellCapacity, perCellCap);
    }

    /** V0.3b: 查 cell 容量（出口宽度覆盖优先）。 */
    private int capAt(int cell) {
        if (perCellCap != null && perCellCap[cell] > 0) return perCellCap[cell];
        return cellCapacity;
    }

    /** FR-14：动态出口变更后刷新 per-cell 容量映射（数组长度必须与网格一致）。 */
    public void updatePerCellCapacity(int[] caps) {
        this.perCellCap = caps;
        this.lateral.updatePerCellCapacity(caps);
    }

    /** Phase 3a 兼容构造：无避烟/无 stuck 判定/无侧向绕行。 */
    public MovementResolver(Grid2D grid, AgentRecords records,
                            int cellCapacity, int maxCellsPerStep,
                            double baseSpeedCellPerSec, double smokeSpeedPenalty) {
        this(grid, records, cellCapacity, maxCellsPerStep, baseSpeedCellPerSec,
             smokeSpeedPenalty, 500.0, 100, false);
    }

    public void resolve(double[] currentSmoke, double smokeAvoidThresholdOverride,
                        int step, double dt) {
        int n = records.count;
        for (int i = 0; i < n; i++) {
            AgentState st = records.state(i);
            if (!st.isActive()) continue;

            int cellIdx = records.cellIndex[i];
            double smokeHere = (currentSmoke != null) ? currentSmoke[cellIdx] : 0.0;
            double smokeRatio = Math.min(1.0, smokeHere / Math.max(1e-9, this.smokeAvoidThreshold));
            int effectiveMilli = (int) Math.rint(baseSpeedMilli * (1.0 - smokeSpeedPenalty * smokeRatio));

            records.moveAccumulatorMilli[i] += (int) Math.rint(effectiveMilli * dt);

            int movedThisStep = 0;
            boolean blocked = false;
            int newFacing = records.facing[i] & 7;

            while (records.moveAccumulatorMilli[i] >= 1000 && movedThisStep < maxCellsPerStep) {
                int facing = newFacing;
                int[] delta = deltaFromFacing(facing);
                int curX = grid.ix(cellIdx);
                int curY = grid.iy(cellIdx);
                int nextX = curX + delta[0];
                int nextY = curY + delta[1];

                boolean mainOk = grid.inBounds(nextX, nextY)
                        && grid.isPassable(grid.index(nextX, nextY))
                        && records.occupancy(grid.index(nextX, nextY)) < capAt(grid.index(nextX, nextY))
                        && (currentSmoke == null || currentSmoke[grid.index(nextX, nextY)] <= this.smokeAvoidThreshold);
                // 出口通行模型：先过几何/容量/烟气关，最后才消费 token（不可行进时不消耗服务能力）
                if (mainOk && exitFlow != null && grid.cellTypeAt(grid.index(nextX, nextY)) == Grid2D.EXIT) {
                    mainOk = exitFlow.tryPass(grid.exitIndexAt(grid.index(nextX, nextY)), dt);
                }

                if (mainOk) {
                    int nextIdx = grid.index(nextX, nextY);
                    boolean isExit = grid.cellTypeAt(nextIdx) == Grid2D.EXIT;
                    if (isExit && exitFlow != null) {
                        // 通过即离开：不占用出口 cell，吞吐交给 ExitFlowModel 的服务率
                        records.moveAgentLeaving(i, cellIdx, nextIdx);
                        records.moveAccumulatorMilli[i] -= 1000;
                        records.setState(i, AgentState.EVACUATED);
                        records.evacuationStep[i] = step;
                        cellIdx = nextIdx;
                        break;
                    }
                    records.moveAgent(i, cellIdx, nextIdx);
                    records.moveAccumulatorMilli[i] -= 1000;
                    cellIdx = nextIdx;
                    movedThisStep++;
                    newFacing = (byte) facing;
                    if (isExit) {
                        records.setState(i, AgentState.EVACUATED);
                        records.evacuationStep[i] = step;
                        break;
                    }
                    continue;
                }

                // 主方向不可行：尝试侧向绕行（Phase 3b）
                if (lateralAvoidEnabled && movedThisStep == 0) {
                    int alt = lateral.tryAvoid(cellIdx, facing, currentSmoke,
                            this.smokeAvoidThreshold, records.occupancyByCell);
                    if (alt >= 0) {
                        int ax = grid.ix(cellIdx) + DirectionDx(alt);
                        int ay = grid.iy(cellIdx) + DirectionDy(alt);
                        int nextIdx = grid.index(ax, ay);
                        boolean altExit = grid.cellTypeAt(nextIdx) == Grid2D.EXIT;
                        if (altExit && exitFlow != null) {
                            // 侧向进入出口同样受通行模型约束
                            if (!exitFlow.tryPass(grid.exitIndexAt(nextIdx), dt)) {
                                blocked = true;
                                break;
                            }
                            records.moveAgentLeaving(i, cellIdx, nextIdx);
                            records.moveAccumulatorMilli[i] -= 1000;
                            records.setState(i, AgentState.EVACUATED);
                            records.evacuationStep[i] = step;
                            cellIdx = nextIdx;
                            break;
                        }
                        records.moveAgent(i, cellIdx, nextIdx);
                        records.moveAccumulatorMilli[i] -= 1000;
                        cellIdx = nextIdx;
                        movedThisStep++;
                        newFacing = alt;
                        if (altExit) {
                            records.setState(i, AgentState.EVACUATED);
                            records.evacuationStep[i] = step;
                            break;
                        }
                        continue;
                    }
                }

                blocked = true;
                break;
            }

            records.facing[i] = (byte) newFacing;

            if (records.state(i).isTerminal()) {
                records.waitingStreak[i] = 0;
                records.stuckCounter[i] = 0;
            } else if (blocked) {
                records.setState(i, AgentState.WAITING);
                records.waitingStreak[i]++;
                records.waitingTotal[i]++;
                // stuckCounter：cell 坐标与上一步相同才累积（§6.2.3）
                // cellIdx 已在循环中更新；若 blocked 则 cellIdx 未变
                records.stuckCounter[i]++;
                if (records.stuckCounter[i] >= stuckTimeout && records.state(i) != AgentState.STUCK) {
                    records.setState(i, AgentState.STUCK);
                }
            } else {
                if (movedThisStep > 0) {
                    records.setState(i, AgentState.MOVING);
                    records.waitingStreak[i] = 0;
                    records.stuckCounter[i] = 0;
                } else {
                    // 累加器 < 1000，原地等待
                    records.setState(i, AgentState.MOVING);
                }
            }
        }
    }

    private static int DirectionDx(int d) {
        return com.masonfire.grid.Direction.dx(d);
    }

    private static int DirectionDy(int d) {
        return com.masonfire.grid.Direction.dy(d);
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
