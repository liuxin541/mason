package com.masonfire.agent;

import com.masonfire.config.ConfigException;
import com.masonfire.config.SimException;
import com.masonfire.core.SimContext;
import com.masonfire.grid.Grid2D;

import java.util.ArrayList;
import java.util.List;

/**
 * V0.2 Phase 3a 默认智能体模块：组装 {@link SpawnPlacer} + {@link AgentRecords} +
 * {@link MovementResolver}。
 *
 * <p>Phase 3a 范围：初始位置、整数累加器、串行移动、容量检查、出口到达判定。
 * 未接入：流场方向（Phase 3b）、避烟绕行（Phase 3b）、从众（Phase 3c）、
 * 拥堵等待细化、stuck/incapacitated 状态机阈值（Phase 3c）。
 *
 * <p>facing 初始值由 {@link #initialFacing} 按「朝最近出口方向」简化计算；
 * 3b 起由 FlowField 每步覆盖。
 */
public class DefaultAgentModule implements AgentModule {

    public static final String ID = "default";
    public static final String VERSION = "0.2.0-3a";

    private Grid2D grid;
    private AgentRecords records;
    private MovementResolver mover;
    private int cellCapacity;
    private double smokeAvoidThreshold;
    private double[] currentSmoke;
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
        this.cellCapacity = cfg.behavior.cellCapacity;
        this.smokeAvoidThreshold = cfg.behavior.smokeAvoidThreshold;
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

        this.mover = new MovementResolver(
                grid, records,
                cellCapacity,
                cfg.behavior.maxCellsPerStep,
                cfg.behavior.baseSpeed,
                cfg.behavior.smokeSpeedPenalty);
    }

    @Override
    public void step(SimContext ctx, double dt) throws SimException {
        this.step++;
        this.currentSmoke = ctx.smoke.field();
        mover.resolve(currentSmoke, smokeAvoidThreshold, step, dt);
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
    }

    /** 测试访问。 */
    public AgentRecords records() {
        return records;
    }

    /**
     * 简化初始朝向：取距离曼哈顿距离最近的出口 cell 方向。
     * Phase 3b 会由 FlowField 每步覆盖 facing。
     */
    private static int initialFacing(Grid2D grid, int cellIdx, List<com.masonfire.config.ScenarioConfig.Exit> exits) {
        if (exits == null || exits.isEmpty()) {
            return 0;
        }
        int cx = grid.ix(cellIdx);
        int cy = grid.iy(cellIdx);
        int bestDx = 0, bestDy = -1, bestDist = Integer.MAX_VALUE;
        for (com.masonfire.config.ScenarioConfig.Exit e : exits) {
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
        // 选主导分量
        if (Math.abs(bestDx) >= Math.abs(bestDy)) {
            return bestDx >= 0 ? 2 : 6; // E/W
        } else {
            return bestDy >= 0 ? 4 : 0; // S/N
        }
    }
}
