package com.masonfire.agent;

/**
 * V1.2：领域侧智能体模块接口，继承中立契约 {@link com.masonfire.spi.AgentModule}。
 *
 * <p>本接口只保留返回领域类型的扩展点（{@code metrics()} → {@code AgentMetrics}、
 * {@code optionSpecs()} → {@code AgentOptionSpec}），以及把领域指标翻译为内核可读快照的
 * {@link #metricSnapshot()} 默认实现。生命周期与面板自述方法全部继承自中立契约。
 *
 * <p>真实行为模型（default / perceptual / coordinated）与 Mock 均实现本接口；Mock 用于契约测试与回归。
 * 模块仅负责智能体行为，不持有仿真内核状态，异常由内核隔离（SIM-002）。
 */
public interface AgentModule extends com.masonfire.spi.AgentModule {

    /** §9 指标字典原始数据快照；返回 null 表示该模块不提供（指标按 N/A 处理）。 */
    default AgentMetrics metrics() {
        return null;
    }

    /**
     * 领域指标 → 中立快照。状态码到「失能 / stuck」布尔数组的翻译在 {@code AgentMetrics.toSnapshot()}
     * 里完成，内核只吃 {@code analysis.MetricSnapshot}（V1.2 C 类只读视图清零的延续）。
     */
    @Override
    default com.masonfire.analysis.MetricSnapshot metricSnapshot() {
        AgentMetrics m = metrics();
        return m == null ? null : m.toSnapshot();
    }

    /**
     * 模块自述的可调参数清单（单源真源），供 {@code /components} 动态渲染面板表单。
     *
     * <p>默认空表：不声明即"无面板可调项"，行为与之前一致。声明后，服务端会据此
     * 校验 {@code /reconfigure} 传入的 {@code opts}，越界直接拒绝（CFG-009），
     * 不再静默截断。
     *
     * <p>键名必须落在 {@code mason.*} 命名空间内，与 {@code -D} 属性同名。
     */
    default java.util.List<AgentOptionSpec> optionSpecs() {
        return java.util.Collections.emptyList();
    }
}