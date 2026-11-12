package com.masonfire.agent;

import com.masonfire.config.ConfigException;
import com.masonfire.config.ScenarioConfig;
import com.masonfire.config.SimException;
import com.masonfire.core.SimContext;
import com.masonfire.grid.Grid2D;

/**
 * V0.2 Phase 3c 默认智能体模块。
 *
 * <p>组装：SpawnPlacer + AgentRecords + FlowFieldSet + ExitChooser（含 CrowdField）+
 * HerdingDecider + MovementResolver（含侧向避烟、stuck、烟气暴露）。
 *
 * <p>每步：
 * <ol>
 *   <li>L1/L3 流场重算判断；</li>
 *   <li>预算 CrowdField（occupancy/cellCapacity）；</li>
 *   <li>每 agent：HerdingDecider 调整 chosenExit → ExitChooser 选出口 → 设 facing；</li>
 *   <li>MovementResolver 串行移动；</li>
 *   <li>烟气暴露累积；smokeExposure ≥ incapacitationSmokeDose → INCAPACITATED。</li>
 * </ol>
 */
public class DefaultAgentModule implements AgentModule {

    public static final String ID = "default";
    public static final String VERSION = "0.3.1";

    private Grid2D grid;
    private AgentRecords records;
    private MovementResolver mover;
    private ScenarioConfig fullCfg;
    private FlowFieldSet fieldSet;
    private ExitChooser exitChooser;
    private CrowdField crowd;
    private HerdingDecider herding;
    private FlowFieldRecomputeTrigger trigger;
    private int cellCapacity;
    private double smokeAvoidThreshold;
    private int rerouteCooldown;
    private int emergencyRecomputeThreshold;
    private boolean waitingResetOnRecompute;
    private double incapacitationDose;
    private int step;
    // V0.3c 设施
    private final java.util.HashSet<Integer> extinguisherCells = new java.util.HashSet<Integer>();
    private final java.util.List<int[]> exitBlockers = new java.util.ArrayList<int[]>(); // {cell, closeStep, done}

    @Override
    public String id() { return ID; }

    @Override
    public String version() { return VERSION; }

    @Override
    public void init(AgentModuleConfig cfg, SimContext ctx) throws ConfigException, SimException {
        this.grid = ctx.grid;
        this.fullCfg = ctx.config;
        this.cellCapacity = cfg.behavior.cellCapacity;
        this.smokeAvoidThreshold = cfg.behavior.smokeAvoidThreshold;
        this.rerouteCooldown = cfg.behavior.rerouteCooldown;
        this.emergencyRecomputeThreshold = cfg.pathing.emergencyRecomputeThreshold;
        this.waitingResetOnRecompute = cfg.behavior.waitingResetOnRecompute;
        this.incapacitationDose = cfg.behavior.incapacitationSmokeDose;

        int count = cfg.agents.count;
        int[] cells = SpawnPlacer.place(
                grid, count, cfg.agents.spawnMode, cfg.agents.spawnCells,
                ctx.spawnSeed, cellCapacity);

        this.records = new AgentRecords(count, grid.size());
        for (int i = 0; i < count; i++) {
            records.cellIndex[i] = cells[i];
            records.occupy(cells[i]);
            records.facing[i] = (byte) initialFacing(grid, cells[i], cfg.exits);
        }

        double[] smoke0 = ctx.smoke.field();
        this.fieldSet = new FlowFieldSet(grid, ctx.config, smoke0, 0);
        this.exitChooser = new ExitChooser(
                cfg.pathing.flowCostWeight,
                cfg.pathing.smokeExposureWeight,
                cfg.pathing.crowdWeight,
                cfg.pathing.exitCostEpsilon,
                cfg.behavior.incapacitationSmokeDose,
                ctx.dt);
        this.crowd = new CrowdField(grid, cellCapacity);
        this.exitChooser.setCrowdField(crowd);
        this.herding = new HerdingDecider(grid, records,
                cfg.behavior.herdingRadius,
                cfg.behavior.herdingMinNeighbors,
                cfg.behavior.herdingWeight,
                ctx.spawnSeed ^ 0x48455244L); // "HERD" 派生
        this.trigger = new FlowFieldRecomputeTrigger(
                cfg.pathing.recomputeInterval,
                cfg.behavior.smokeBlockThreshold);

        // V0.3b: 出口宽度 → per-cell 容量（每 0.5m 宽容 1 人，下限全局值）
        int[] perCellCap = new int[grid.size()];
        for (ScenarioConfig.Exit ex : cfg.exits) {
            int cap = Math.max(cellCapacity, (int) Math.round(ex.width / 0.5));
            if (ex.cells != null) {
                for (int[] xy : ex.cells) {
                    int idx = grid.index(xy[0], xy[1]);
                    perCellCap[idx] = cap;
                }
            }
        }

        this.mover = new MovementResolver(
                grid, records,
                cellCapacity, perCellCap,
                cfg.behavior.maxCellsPerStep,
                cfg.behavior.baseSpeed,
                cfg.behavior.smokeSpeedPenalty,
                cfg.behavior.smokeAvoidThreshold,
                cfg.behavior.stuckTimeout,
                cfg.behavior.lateralAvoidEnabled);

        assignExits();
        crowd.rebuildPaths(fieldSet);

        // V0.3c：解析 facilities
        if (fullCfg.facilities != null) {
            for (ScenarioConfig.Facility f : fullCfg.facilities) {
                if (f.cell == null || f.cell.length < 2) continue;
                int idx = grid.index(f.cell[0], f.cell[1]);
                if ("extinguisher".equals(f.type)) {
                    extinguisherCells.add(idx);
                } else if ("exit-blocker".equals(f.type)) {
                    int closeStep = (int) Math.rint(f.capacity / Math.max(1e-9, ctx.dt));
                    exitBlockers.add(new int[]{idx, closeStep, 0});
                }
            }
        }
    }

    private void recomputeFieldSet(double[] smoke, int step) {
        fieldSet = new FlowFieldSet(grid, fullCfg, smoke, step);
        trigger.onRecomputed();
        crowd.rebuildPaths(fieldSet);
        if (waitingResetOnRecompute) {
            for (int i = 0; i < records.count; i++) records.waitingStreak[i] = 0;
        }
    }

    @Override
    public void step(SimContext ctx, double dt) throws SimException {
        this.step++;
        double[] smoke = ctx.smoke.field();

        // V0.3c FR-14：出口动态关闭
        boolean gridChanged = false;
        for (int[] blk : exitBlockers) {
            if (blk[2] == 0 && step >= blk[1]) {
                grid.setCellTypeAt(blk[0], Grid2D.IMPASSABLE);
                blk[2] = 1;
                gridChanged = true;
            }
        }
        if (gridChanged) {
            recomputeFieldSet(smoke, step);
        }

        if (trigger.shouldRecompute(step, smoke)) {
            recomputeFieldSet(smoke, step);
        }

        int stuckWaiters = 0;
        for (int i = 0; i < records.count; i++) {
            AgentState st = records.state(i);
            if (st.isActive() && records.waitingStreak[i] >= rerouteCooldown) stuckWaiters++;
        }
        if (stuckWaiters >= emergencyRecomputeThreshold) {
            recomputeFieldSet(smoke, step);
        }

        // V0.3b：预算拥堵场 + 每步刷新路径平均 C(e)
        crowd.update(records.occupancyByCell);
        crowd.rebuildPaths(fieldSet);

        assignExits();

        mover.resolve(smoke, smokeAvoidThreshold, step, dt);

        // V0.3c FR-13：agent 到达灭火器 → 清除相邻火焰
        if (!extinguisherCells.isEmpty()) {
            for (int i = 0; i < records.count; i++) {
                AgentState st = records.state(i);
                if (!st.isActive()) continue;
                int cell = records.cellIndex[i];
                if (extinguisherCells.remove(cell)) {
                    int fx = grid.ix(cell);
                    int fy = grid.iy(cell);
                    ctx.fire.applyExtinguish(fx, fy, 1, 100.0);
                }
            }
        }

        // 烟气暴露 + incapacitated
        for (int i = 0; i < records.count; i++) {
            AgentState st = records.state(i);
            if (st.isActive()) {
                records.smokeExposure[i] += smoke[records.cellIndex[i]] * dt;
                if (records.smokeExposure[i] >= incapacitationDose) {
                    records.setState(i, AgentState.INCAPACITATED);
                }
            }
        }
    }

    private void assignExits() {
        for (int i = 0; i < records.count; i++) {
            AgentState st = records.state(i);
            if (!st.isActive()) continue;
            // 3c：从众调整 chosenExit
            int herdExit = herding.decide(i);
            records.chosenExit[i] = (short) herdExit;

            int cell = records.cellIndex[i];
            int chosen = exitChooser.choose(fieldSet, cell);
            if (chosen >= 0) {
                records.chosenExit[i] = (short) chosen;
                int d = fieldSet.field(chosen).directionAt(cell);
                if (d >= 0) records.facing[i] = (byte) d;
            }
        }
    }

    @Override
    public AgentOutput collectOutput() {
        AgentOutput out = new AgentOutput();
        if (records == null) return out;
        for (int i = 0; i < records.count; i++) {
            AgentOutput.AgentFrame f = new AgentOutput.AgentFrame();
            f.agentId = AgentRecords.agentId(i);
            int cell = records.cellIndex[i];
            f.cell = cell < 0 ? new int[]{0, 0} : new int[]{grid.ix(cell), grid.iy(cell)};
            f.state = records.state(i).name().toLowerCase();
            f.facing = records.facing[i] & 7;
            f.smokeExposure = records.smokeExposure[i];
            out.frames.add(f);
        }
        return out;
    }

    @Override
    public void shutdown() {
        this.records = null;
        this.mover = null;
        this.fieldSet = null;
    }

    public AgentRecords records() { return records; }

    private static int initialFacing(Grid2D grid, int cellIdx, java.util.List<ScenarioConfig.Exit> exits) {
        if (exits == null || exits.isEmpty()) return 0;
        int cx = grid.ix(cellIdx);
        int cy = grid.iy(cellIdx);
        int bestDx = 0, bestDy = -1, bestDist = Integer.MAX_VALUE;
        for (ScenarioConfig.Exit e : exits) {
            if (e == null || !e.enabled || e.cells == null) continue;
            for (int[] ec : e.cells) {
                if (ec == null || ec.length != 2) continue;
                int dx = ec[0] - cx;
                int dy = ec[1] - cy;
                int dist = Math.abs(dx) + Math.abs(dy);
                if (dist < bestDist) { bestDist = dist; bestDx = dx; bestDy = dy; }
            }
        }
        if (Math.abs(bestDx) >= Math.abs(bestDy)) return bestDx >= 0 ? 2 : 6;
        else return bestDy >= 0 ? 4 : 0;
    }
}
