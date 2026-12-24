package com.masonfire.facility;

import com.masonfire.config.ScenarioConfig;
import com.masonfire.core.SimContext;
import com.masonfire.output.RunWriter;
import com.masonfire.spi.FacilitySystem;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 设施注册表：构建插件、逐步更新、隔离异常、汇总事件与指标（FR-13 / FR-16）。
 *
 * <p>异常隔离（AC-13-02）：init 或 update 抛 {@link PluginException} 时禁用该设施、
 * 记录 {@code facility_failed} 事件与错误码，其余设施不受影响。
 *
 * <p>指标（facility-plugin.md §7）：{@code facility_usage} = 使用次数 / 可用次数 × 100（%）；
 * {@code facility_breach_time} = 窗户破拆累计秒数（FR-14 AC-14-02）。
 */
public final class FacilityRegistry implements FacilitySystem {

    private final SimContext sim;
    private final List<FacilityPlugin> plugins = new ArrayList<FacilityPlugin>();
    private final Map<String, String> disabledReasons = new LinkedHashMap<String, String>();

    public FacilityRegistry(ScenarioConfig cfg, SimContext sim) {
        this.sim = sim;
        if (cfg.facilities == null) {
            return;
        }
        for (ScenarioConfig.Facility f : cfg.facilities) {
            FacilityType type = FacilityType.of(f.type);
            if (type == null) {
                continue; // ConfigLoader 已按 CFG-001 拒绝，正常不会走到
            }
            FacilitySpec spec = FacilitySpec.from(f, type, sim.grid);
            FacilityPlugin plugin = create(spec);
            try {
                plugin.init(spec, sim);
                plugins.add(plugin);
            } catch (PluginException e) {
                disabledReasons.put(spec.facilityId, e.getErrorCode());
                markError(e.getErrorCode());
                emit("facility_failed", spec.facilityId, 0, 0.0,
                        "reason", "init_failed", "errorCode", e.getErrorCode(), "message", e.getMessage());
            }
        }
    }

    private static FacilityPlugin create(FacilitySpec spec) {
        switch (spec.type) {
            case HYDRANT:
                return new HydrantPlugin();
            case WINDOW:
                return new WindowPlugin();
            case RESCUE:
                return new RescuePlugin();
            case EXIT_BLOCKER:
            default:
                return new ExitBlockerPlugin();
        }
    }

    /**
     * V1.2 {@link FacilitySystem} 契约入口：内核只传 {@link SimContext}，本类自建领域上下文
     * （{@code ctx.step}/{@code ctx.time} 由内核在每步第 1 步之前写入，此处必然就位）。
     */
    @Override
    public void update(SimContext sim, double dt) {
        update(new FacilityContext(sim, sim.agentView, sim.step, sim.time), dt);
    }

    /** §6.2.7 第 3 步：更新全部启用设施。 */
    public void update(FacilityContext ctx, double dt) {
        for (FacilityPlugin p : plugins) {
            if (!p.enabled()) {
                continue;
            }
            try {
                p.update(ctx, dt);
            } catch (PluginException e) {
                p.disable(e.getErrorCode());
                disabledReasons.put(p.facilityId(), e.getErrorCode());
                markError(e.getErrorCode());
                emit("facility_failed", p.facilityId(), ctx.step, ctx.time,
                        "reason", "update_failed", "errorCode", e.getErrorCode(),
                        "message", e.getMessage());
            }
        }
    }

    /** 是否任一本步改变了出口集合（供调用方触发 L1 重算 + agent_reroute 事件）。 */
    public boolean hasPendingExitChange() {
        for (FacilityPlugin p : plugins) {
            if (p.exitChangePending()) {
                return true;
            }
        }
        return false;
    }

    public void clearExitChanges() {
        for (FacilityPlugin p : plugins) {
            p.clearExitChange();
        }
    }

    /** FR-09 / §7.3：写 facility_usage 与 facility_breach_time。 */
    public void writeMetrics(RunWriter writer) {
        Map<String, Object> usage = new LinkedHashMap<String, Object>();
        Map<String, Object> breach = new LinkedHashMap<String, Object>();
        for (FacilityPlugin p : plugins) {
            int avail = p.availableCount();
            double pct = avail <= 0 ? 0.0 : (100.0 * p.usedCount() / avail);
            usage.put(p.facilityId(), pct);
            // 仅已开启的窗户记录破拆耗时；未开启时给出 0.0 会被误读为「瞬时破拆」
            if (p.type() == FacilityType.WINDOW && p.usedCount() > 0) {
                breach.put(p.facilityId(), p.breachElapsedSeconds());
            }
        }
        // 被禁用设施仍出现在指标中，使用率记 0，便于对比实验追溯
        for (Map.Entry<String, String> e : disabledReasons.entrySet()) {
            if (!usage.containsKey(e.getKey())) {
                usage.put(e.getKey(), 0.0);
            }
        }
        writer.putMetric("facility_usage", usage);
        writer.putMetric("facility_breach_time", breach);
    }

    public List<FacilityPlugin> plugins() {
        return plugins;
    }

    public Map<String, String> disabledReasons() {
        return disabledReasons;
    }

    /** 供模块/内核使用的便利方法：某 id 是否可用。 */
    public boolean isEnabled(String facilityId) {
        for (FacilityPlugin p : plugins) {
            if (p.facilityId().equals(facilityId)) {
                return p.enabled();
            }
        }
        return false;
    }

    private void markError(String code) {
        if (code == null) {
            return;
        }
        if (!sim.manifest.errorCodes.contains(code)) {
            sim.manifest.errorCodes.add(code);
        }
    }

    private void emit(String type, String facilityId, int step, double time, Object... kv) {
        Map<String, Object> extras = new LinkedHashMap<String, Object>();
        extras.put("facilityId", facilityId);
        for (int i = 0; i + 1 < kv.length; i += 2) {
            extras.put(String.valueOf(kv[i]), kv[i + 1]);
        }
        sim.runWriter.addEvent(type, step, time, extras);
    }
}
