package com.masonfire.facility;

import com.masonfire.spi.AgentContext;

import com.masonfire.core.SimContext;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 救援队契约位（FR-15，effectType=guide，magnitudeUnit=person_per_s）。
 *
 * <p>救援队的进入/搜索/引导由 {@code com.masonfire.agent.RescueDirector} 实现（PRD FR-15 要求
 * 复用同一全局流场，不引入独立寻路）。本插件只承担设施侧契约：
 * 暴露 guide 效果、统计「救援队到达该设施 cell」的使用次数，供 {@code facility_usage} 输出。
 */
public final class RescuePlugin implements FacilityPlugin {

    private FacilitySpec spec;
    private boolean enabled;
    private int used;

    @Override
    public String facilityId() {
        return spec == null ? "" : spec.facilityId;
    }

    @Override
    public FacilityType type() {
        return FacilityType.RESCUE;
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
        if (!"person_per_s".equals(spec.magnitudeUnit)) {
            throw new PluginException("CFG-008",
                    "guide requires magnitudeUnit person_per_s, got " + spec.magnitudeUnit);
        }
    }

    @Override
    public void update(FacilityContext ctx, double dt) throws PluginException {
        if (!enabled || ctx.time + 1e-12 < spec.activationTime) {
            return;
        }
        AgentContext agents = ctx.agents;
        for (int i = 0; i < agents.agentCount(); i++) {
            String id = agents.agentIdOf(i);
            if (id == null || !id.startsWith("rescue-")) {
                continue;
            }
            if (agents.cellOf(i) != spec.cellIndex) {
                continue;
            }
            used++;
            Map<String, Object> extras = new LinkedHashMap<String, Object>();
            extras.put("facilityId", spec.facilityId);
            extras.put("agentId", id);
            extras.put("effectType", "guide");
            ctx.sim.runWriter.addEvent("facility_used", ctx.step, ctx.time, extras);
        }
    }

    @Override
    public FacilityEffect queryEffect(AgentContext agent) {
        return new FacilityEffect(spec.facilityId, "guide", spec.magnitude, "person_per_s", spec.range, enabled);
    }

    @Override
    public int usedCount() {
        return used;
    }

    @Override
    public int availableCount() {
        return spec == null ? 1 : Math.max(1, spec.availableUses());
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
        // 救援队不改出口集合
    }

    @Override
    public void disable(String reasonCode) {
        this.enabled = false;
    }
}
