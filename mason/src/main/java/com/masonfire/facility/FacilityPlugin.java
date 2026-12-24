package com.masonfire.facility;

import com.masonfire.spi.AgentContext;

import com.masonfire.core.SimContext;

/**
 * 设施插件契约（docs/spec/facility-plugin.md §2）。
 *
 * <p>异常只能通过 {@link PluginException} 上报；隔离层（{@link FacilityRegistry}）catch 后
 * 禁用该设施并记录 {@code facility_failed} 事件，其他设施继续（AC-13-02）。
 */
public interface FacilityPlugin {

    String facilityId();

    FacilityType type();

    FacilitySpec spec();

    /** 是否仍参与效果；init/update 抛异常后被置为 false。 */
    boolean enabled();

    /** 初始化失败时抛 {@code PluginException("MOD-001", ...)}。 */
    void init(FacilitySpec spec, SimContext sim) throws PluginException;

    /** 每步更新；失败抛 {@code PluginException("SIM-002", ...)}。 */
    void update(FacilityContext ctx, double dt) throws PluginException;

    /** 必须返回非 null；无效果返回 {@code active=false}。 */
    FacilityEffect queryEffect(AgentContext agent);

    /** 已被使用的次数（facility_usage 分子）。 */
    int usedCount();

    /** 可用次数（facility_usage 分母）。 */
    int availableCount();

    /** 窗户破拆累计耗时（s）；非窗户类型返回 0。 */
    double breachElapsedSeconds();

    /** 本步是否改变了出口集合（新增动态出口 / 关闭出口），由注册表汇总。 */
    boolean exitChangePending();

    void clearExitChange();

    /** 由注册表调用：因异常禁用该设施。 */
    void disable(String reasonCode);
}
