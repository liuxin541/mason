package com.masonfire.agent;

import com.masonfire.config.ConfigException;
import com.masonfire.config.ScenarioConfig;
import com.masonfire.config.SimException;
import com.masonfire.core.SimContext;
import com.masonfire.grid.Grid2D;

/**
 * V0.2 Phase 3b 默认智能体模块。
 *
 * <p>组装：{@link SpawnPlacer} + {@link AgentRecords} + {@link FlowFieldSet} +
 * {@link ExitChooser} + {@link MovementResolver}（含侧向避烟与 stuck 判定）。
 *
 * <p>每步流程：
 * <ol>
 *   <li>L1 触发判断（{@link FlowFieldRecomputeTrigger}）：周期/出口变化/烟气阻断数变化 → 重算流场；</li>
 *   <li>L3 紧急重算：waitingStreak ≥ rerouteCooldown 的 active agent 数 ≥ emergencyRecomputeThreshold
 *       → 强制重算；</li>
 *   <li>每个 active agent：ExitChooser 选出口 → facing = chosen field.directionAt(cell)；</li>
 *   <li>MovementResolver 整数累加器串行移动（含七方向侧向绕行 + stuck 判定）。</li>
 * </ol>
 */
public class DefaultAgentModule implements AgentModule {

    public static final String ID = "default";
    public static final String VERSION = "0.2.0-3b";

    private Grid2D grid;
    private AgentRecords records;
    private MovementResolver mover;
    private ScenarioConfig fullCfg;
    private FlowFieldSet fieldSet;
    private ExitChooser exitChooser;
    private FlowFieldRecomputeTrigger trigger;
    private int cellCapacity;
    private double smokeAvoidThreshold;
    private int rerouteCooldown;
    private int emergencyRecomputeThreshold;
    private boolean waitingResetOnRecompute;
    private int step;

    @Override
    public String id() {
        return ID;
    }

    @Override
    public String version() {
        return VERSION;
    }

    @Override
    public void init(AgentModuleConfig cfg, SimContext ctx) throws ConfigException, SimException {
        this.grid = ctx.grid;
        this.fullCfg = ctx.config;
        this.cellCapacity = cfg.behavior.cellCapacity;
        this.smokeAvoidThreshold = cfg.behavior.smokeAvoidThreshold;
        this.rerouteCooldown = cfg.behavior.rerouteCooldown;
        this.emergencyRecomputeThreshold = cfg.pathing.emergencyRecomputeThreshold;
        this.waitingResetOnRecompute = cfg.behavior.waitingResetOnRecompute;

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

        // Phase 3b：流场 + 出口选择器 + L1 触发
        double[] smoke0 = ctx.smoke.field();
        this.fieldSet = new FlowFieldSet(grid, ctx.config, smoke0, 0);
        this.exitChooser = new ExitChooser(
                cfg.pathing.flowCostWeight,
                cfg.pathing.smokeExposureWeight,
                cfg.pathing.crowdWeight,
                cfg.pathing.exitCostEpsilon,
                cfg.behavior.incapacitationSmokeDose,
                ctx.dt);
        this.trigger = new FlowFieldRecomputeTrigger(
                cfg.pathing.recomputeInterval,
                cfg.behavior.smokeBlockThreshold);

        this.mover = new MovementResolver(
                grid, records,
                cellCapacity,
                cfg.behavior.maxCellsPerStep,
                cfg.behavior.baseSpeed,
                cfg.behavior.smokeSpeedPenalty,
                cfg.behavior.smokeAvoidThreshold,
                cfg.behavior.stuckTimeout,
                cfg.behavior.lateralAvoidEnabled);

        // 初始选出口
        assignExits();
    }

    @Override
    public void step(SimContext ctx, double dt) throws SimException {
        this.step++;
        double[] smoke = ctx.smoke.field();

        // L1 重算
        if (trigger.shouldRecompute(step, smoke)) {
            fieldSet = new FlowFieldSet(grid, fullCfg, smoke, step);
            trigger.onRecomputed();
            if (waitingResetOnRecompute) {
                for (int i = 0; i < records.count; i++) {
                    records.waitingStreak[i] = 0;
                }
            }
        }

        // L3 紧急重算：统计长等待 agent
        int stuckWaiters = 0;
        for (int i = 0; i < records.count; i++) {
            AgentState st = records.state(i);
            if (st.isActive() && records.waitingStreak[i] >= rerouteCooldown) {
                stuckWaiters++;
            }
        }
        if (stuckWaiters >= emergencyRecomputeThreshold) {
            fieldSet = new FlowFieldSet(grid, fullCfg, smoke, step);
            trigger.onRecomputed();
            for (int i = 0; i < records.count; i++) {
                records.waitingStreak[i] = 0;
            }
        }

        // 每步选出口 + 更新 facing
        assignExits();

        // 移动
        mover.resolve(smoke, smokeAvoidThreshold, step, dt);

        // 烟气累积暴露（Phase 3b 简化：按当前 cell 烟气 × dt 累加）
        for (int i = 0; i < records.count; i++) {
            AgentState st = records.state(i);
            if (st.isActive()) {
                double s = smoke[records.cellIndex[i]];
                records.smokeExposure[i] += s * dt;
            }
        }
    }

    private void assignExits() {
        for (int i = 0; i < records.count; i++) {
            AgentState st = records.state(i);
            if (!st.isActive()) continue;
            int cell = records.cellIndex[i];
            int chosen = exitChooser.choose(fieldSet, cell);
            if (chosen >= 0) {
                records.chosenExit[i] = (short) chosen;
                int d = fieldSet.field(chosen).directionAt(cell);
                if (d >= 0) {
                    records.facing[i] = (byte) d;
                }
            }
        }
    }

    @Override
    public AgentOutput collectOutput() {
        AgentOutput out = new AgentOutput();
        if (records == null) {
            return out;
        }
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

    public AgentRecords records() {
        return records;
    }

    private static int initialFacing(Grid2D grid, int cellIdx, java.util.List<ScenarioConfig.Exit> exits) {
        if (exits == null || exits.isEmpty()) {
            return 0;
        }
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
                if (dist < bestDist) {
                    bestDist = dist;
                    bestDx = dx;
                    bestDy = dy;
                }
            }
        }
        if (Math.abs(bestDx) >= Math.abs(bestDy)) {
            return bestDx >= 0 ? 2 : 6;
        } else {
            return bestDy >= 0 ? 4 : 0;
        }
    }
}
