package com.masonfire.facility;

import com.masonfire.config.ScenarioConfig;
import com.masonfire.core.SimContext;
import com.masonfire.grid.Grid2D;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 窗户逃生 / 破拆点插件（FR-14，effectType=escape，magnitudeUnit=m）。
 *
 * <p>行为：Agent 到达窗户 cell（脚下或 4 邻域，容差取 {@code range}）开始破拆，
 * 累计 {@code breachSeconds} 后开启。开启即把该 cell 注册为新出口（exitId = facilityId），
 * 并触发 L1 流场重算 + {@code agent_reroute} 事件（由调用方依据 {@link #exitChangePending()} 完成）。
 *
 * <p>为何允许"邻域"而非仅"脚下"：窗户位于建筑外墙，外墙 cell 在 {@link Grid2D} 中为
 * {@code IMPASSABLE}，Agent 在破拆前物理上无法站上去；因此以 manhattan 距离 ≤ {@code range}
 * 视为"到达窗前"，与 FR-14 "窗口可破拆"的语义一致，且不改动网格可通行性语义。
 *
 * <p>边界（AC-14-04 / AC-14-05）：
 * <ul>
 *   <li>出口总数将超 {@code simulation.maxExits} → {@code PluginException("CFG-011")}，
 *       窗户保持不可用；</li>
 *   <li>流场内存投影超 {@code simulation.flowfieldMemoryBudgetMB} → {@code CFG-012}，同样保持不可用。</li>
 * </ul>
 *
 * <p>{@code magnitude} 表示可开启宽度（m），作为新出口的 {@code width} 参与 per-cell 容量计算。
 */
public final class WindowPlugin implements FacilityPlugin {

    /** 每个出口每 cell 的流场内存投影（cost 4 + dir 2 + order 4 + nxt 4 + settled 1 + wp 1 + 余量 4）。 */
    public static final int FIELD_BYTES_PER_CELL = 20;

    private FacilitySpec spec;
    private boolean enabled;
    private boolean opened;
    private boolean exitChange;
    private int used;
    private double breachElapsed;

    @Override
    public String facilityId() {
        return spec == null ? "" : spec.facilityId;
    }

    @Override
    public FacilityType type() {
        return FacilityType.WINDOW;
    }

    @Override
    public FacilitySpec spec() {
        return spec;
    }

    @Override
    public boolean enabled() {
        return enabled;
    }

    @Override
    public void init(FacilitySpec spec, SimContext sim) throws PluginException {
        this.spec = spec;
        this.enabled = spec.enabled;
        if (!"m".equals(spec.magnitudeUnit)) {
            throw new PluginException("CFG-008", "escape requires magnitudeUnit m, got " + spec.magnitudeUnit);
        }
    }

    @Override
    public void update(FacilityContext ctx, double dt) throws PluginException {
        if (!enabled || opened || ctx.time + 1e-12 < spec.activationTime) {
            return;
        }
        AgentContext agents = ctx.agents;
        boolean someoneBreaching = false;
        int reach = Math.max(1, (int) Math.round(spec.range));
        for (int i = 0; i < agents.agentCount(); i++) {
            if (!agents.isActive(i)) {
                continue;
            }
            int c = agents.cellOf(i);
            if (c < 0) {
                continue;
            }
            int dist = Math.abs(ctx.sim.grid.ix(c) - spec.ix) + Math.abs(ctx.sim.grid.iy(c) - spec.iy);
            if (dist <= reach) {
                someoneBreaching = true;
                break;
            }
        }
        if (!someoneBreaching) {
            return;
        }
        breachElapsed += dt;
        if (breachElapsed + 1e-12 < spec.breachSeconds) {
            return;
        }
        open(ctx);
    }

    /** 破拆完成 → 注册动态出口；失败抛 CFG-011 / CFG-012，窗户保持不可用。 */
    private void open(FacilityContext ctx) throws PluginException {
        Grid2D grid = ctx.sim.grid;
        int active = countActiveExits(grid);
        int maxExits = ctx.sim.config.simulation.maxExits;
        if (active + 1 > maxExits) {
            throw new PluginException("CFG-011",
                    "dynamic exit " + spec.facilityId + " would exceed simulation.maxExits " + maxExits);
        }
        double projectedMb = (active + 1.0) * grid.size() * FIELD_BYTES_PER_CELL / (1024.0 * 1024.0);
        int budgetMb = ctx.sim.config.simulation.flowfieldMemoryBudgetMB;
        if (projectedMb > budgetMb) {
            throw new PluginException("CFG-012",
                    "dynamic exit " + spec.facilityId + " exceeds flowfieldMemoryBudgetMB "
                            + budgetMb + " (projected " + String.format(java.util.Locale.ROOT, "%.1f", projectedMb) + " MB)");
        }

        List<int[]> cells = new ArrayList<int[]>(1);
        cells.add(new int[]{spec.ix, spec.iy});
        grid.markExitCells(spec.facilityId, cells);

        ScenarioConfig.Exit ex = new ScenarioConfig.Exit();
        ex.exitId = spec.facilityId;
        ex.width = spec.magnitude;
        ex.enabled = true;
        ex.cells = cells;
        ctx.sim.config.exits.add(ex);

        opened = true;
        exitChange = true;
        used = 1;

        Map<String, Object> extras = new LinkedHashMap<String, Object>();
        extras.put("facilityId", spec.facilityId);
        extras.put("effectType", "escape");
        extras.put("exitId", spec.facilityId);
        extras.put("breachSeconds", breachElapsed);
        ctx.sim.runWriter.addEvent("facility_used", ctx.step, ctx.time, extras);
    }

    /** 仍拥有至少一个 EXIT cell 的出口数（关闭的出口不计）。 */
    public static int countActiveExits(Grid2D grid) {
        boolean[] seen = new boolean[grid.exitIds().size()];
        for (int i = 0; i < grid.size(); i++) {
            short id = grid.exitIndexAt(i);
            if (id >= 0 && grid.cellTypeAt(i) == Grid2D.EXIT) {
                seen[id] = true;
            }
        }
        int n = 0;
        for (boolean b : seen) {
            if (b) {
                n++;
            }
        }
        return n;
    }

    @Override
    public FacilityEffect queryEffect(AgentContext agent) {
        return new FacilityEffect(spec.facilityId, "escape", spec.magnitude, "m", spec.range, enabled && !opened);
    }

    @Override
    public int usedCount() {
        return used;
    }

    @Override
    public int availableCount() {
        return 1;
    }

    @Override
    public double breachElapsedSeconds() {
        return breachElapsed;
    }

    @Override
    public boolean exitChangePending() {
        return exitChange;
    }

    @Override
    public void clearExitChange() {
        exitChange = false;
    }

    @Override
    public void disable(String reasonCode) {
        this.enabled = false;
    }

    public boolean isOpened() {
        return opened;
    }
}
