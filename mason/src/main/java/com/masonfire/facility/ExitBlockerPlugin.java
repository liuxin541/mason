package com.masonfire.facility;

import com.masonfire.spi.AgentContext;

import com.masonfire.core.SimContext;
import com.masonfire.grid.Grid2D;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 预设关闭出口设施（FR-14 反向用例，type=exit-blocker）。
 *
 * <p>到 {@code activationTime} 时把所在 exit cell 置 {@code impassable} 并清除 exitId
 * （§6.2.12 / AC-14-07），触发 L1 流场重算与 {@code agent_reroute} 事件。
 *
 * <p>兼容 V0.3c 旧配置：未显式给 {@code activationTime} 时，沿用 {@code capacity} 作为关闭时刻（s）。
 */
public final class ExitBlockerPlugin implements FacilityPlugin {

    private FacilitySpec spec;
    private boolean enabled;
    private boolean closed;
    private boolean exitChange;
    private int used;

    @Override
    public String facilityId() {
        return spec == null ? "" : spec.facilityId;
    }

    @Override
    public FacilityType type() {
        return FacilityType.EXIT_BLOCKER;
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
        if (sim.grid.cellTypeAt(spec.cellIndex) != Grid2D.EXIT) {
            throw new PluginException("CFG-001",
                    "exit-blocker " + spec.facilityId + " cell is not an exit cell");
        }
    }

    private double closeTime() {
        return spec.activationTime > 0 ? spec.activationTime : spec.capacity;
    }

    @Override
    public void update(FacilityContext ctx, double dt) throws PluginException {
        if (!enabled || closed || ctx.time + 1e-12 < closeTime()) {
            return;
        }
        if (!ctx.sim.grid.clearExitAt(spec.cellIndex)) {
            throw new PluginException("SIM-002", "exit cell already closed: " + spec.facilityId);
        }
        closed = true;
        exitChange = true;
        used = 1;
        Map<String, Object> extras = new LinkedHashMap<String, Object>();
        extras.put("facilityId", spec.facilityId);
        extras.put("effectType", "close");
        extras.put("cell", new int[]{spec.ix, spec.iy});
        ctx.sim.runWriter.addEvent("facility_used", ctx.step, ctx.time, extras);
    }

    @Override
    public FacilityEffect queryEffect(AgentContext agent) {
        return FacilityEffect.inactive(spec.facilityId, "close", null, spec.range);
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
        return 0.0;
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

    public boolean isClosed() {
        return closed;
    }
}
