package com.masonfire.facility;

import com.masonfire.spi.AgentContext;

import com.masonfire.spi.FireBlockChange;

import com.masonfire.core.SimContext;
import com.masonfire.fire.FireModel;

import java.util.List;
import java.util.Map;

/**
 * 消防栓 / 灭火器插件（FR-13，effectType=extinguish，magnitudeUnit=kW）。
 *
 * <p>触发：任一可行动 Agent 进入 {@code range}（曼哈顿距离，cell）内即视为使用一次；
 * 对范围内 {@code fireIntensity} 按 FR-03 衰减公式作用，{@code cellType} 不变（AC-13-05）。
 * 每次使用受 {@link FacilitySpec#availableUses()} 限制，用尽后不再生效。
 */
public final class HydrantPlugin implements FacilityPlugin {

    private FacilitySpec spec;
    private boolean enabled;
    private int used;
    private int lastAgent = -1;

    @Override
    public String facilityId() {
        return spec == null ? "" : spec.facilityId;
    }

    @Override
    public FacilityType type() {
        return FacilityType.HYDRANT;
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
        if (!"kW".equals(spec.magnitudeUnit)) {
            throw new PluginException("CFG-008", "extinguish requires magnitudeUnit kW, got " + spec.magnitudeUnit);
        }
        if (spec.magnitude <= 0) {
            throw new PluginException("CFG-008", "extinguish requires magnitude > 0");
        }
    }

    @Override
    public void update(FacilityContext ctx, double dt) throws PluginException {
        if (!enabled || used >= spec.availableUses() || ctx.time + 1e-12 < spec.activationTime) {
            return;
        }
        AgentContext agents = ctx.agents;
        for (int i = 0; i < agents.agentCount(); i++) {
            if (!agents.isActive(i)) {
                continue;
            }
            int cell = agents.cellOf(i);
            if (cell < 0) {
                continue;
            }
            int dist = Math.abs(ctx.sim.grid.ix(cell) - spec.ix) + Math.abs(ctx.sim.grid.iy(cell) - spec.iy);
            if (dist > spec.range) {
                continue;
            }
            List<FireBlockChange> cleared =
                    ctx.sim.fire.applyExtinguish(spec.ix, spec.iy, (int) Math.round(spec.range), spec.magnitude);
            ctx.sim.pendingFireBlockChanges.addAll(cleared);
            used++;
            lastAgent = i;
            Map<String, Object> extras = new java.util.LinkedHashMap<String, Object>();
            extras.put("facilityId", spec.facilityId);
            extras.put("agentId", agents.agentIdOf(i));
            extras.put("effectType", "extinguish");
            extras.put("magnitude", spec.magnitude);
            extras.put("magnitudeUnit", spec.magnitudeUnit);
            ctx.sim.runWriter.addEvent("facility_used", ctx.step, ctx.time, extras);
            return;
        }
    }

    @Override
    public FacilityEffect queryEffect(AgentContext agent) {
        boolean active = enabled && used < spec.availableUses();
        return new FacilityEffect(spec.facilityId, "extinguish", spec.magnitude, "kW", spec.range, active);
    }

    @Override
    public int usedCount() {
        return used;
    }

    @Override
    public int availableCount() {
        return spec == null ? 1 : spec.availableUses();
    }

    @Override
    public double breachElapsedSeconds() {
        return 0.0;
    }

    @Override
    public boolean exitChangePending() {
        return false;
    }

    @Override
    public void clearExitChange() {
        // 消防栓不改出口集合
    }

    @Override
    public void disable(String reasonCode) {
        this.enabled = false;
    }

    /** 最近一次使用该设施的 Agent 序号（-1 未使用），供测试断言。 */
    public int lastAgent() {
        return lastAgent;
    }
}
