package com.masonfire.spi;

import com.masonfire.core.SimContext;
import com.masonfire.output.RunWriter;

/**
 * 设施子系统的中立契约（V1.2 内核解耦）。
 *
 * <p>内核（{@code core.SimEngine}）只按本契约驱动 PRD §6.2.7 第 3 步（设施更新）与收尾指标，
 * 不再 import {@code com.masonfire.facility} 任何类型；实现由应用层装配（{@link FacilitySystemFactory}）。
 *
 * <p>为什么把「每步上下文」收进实现：{@code facility.FacilityContext} 需要同时携带
 * {@code sim}、{@code agents} 视图、{@code step}/{@code time}。这些量在 {@link SimContext} 上
 * 已全部可得（{@code step}/{@code time} 在每步第 1 步之前写入，第 3 步必然就位），
 * 由实现自行组装即可，内核无需知道领域上下文的形状。
 */
public interface FacilitySystem {

    /**
     * §6.2.7 第 3 步：按 {@code ctx.step} / {@code ctx.time} / {@code ctx.agentView} 更新全部启用设施。
     * 插件异常由实现隔离（AC-13-02），不向内核抛出。
     */
    void update(SimContext ctx, double dt);

    /** FR-09 / §7.3：写 {@code facility_usage} 与 {@code facility_breach_time}。 */
    void writeMetrics(RunWriter writer);

    /** 是否任一本步改变了出口集合（供调用方触发 L1 重算 + agent_reroute 事件）。 */
    boolean hasPendingExitChange();

    void clearExitChanges();
}