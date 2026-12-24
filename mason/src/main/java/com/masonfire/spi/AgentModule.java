package com.masonfire.spi;

import com.masonfire.config.ConfigException;
import com.masonfire.config.SimException;
import com.masonfire.core.SimContext;

/**
 * 智能体模块的中立契约（V1.2 内核解耦；PRD-PROD §6.2 / docs/spec/agent-module.md §1）。
 *
 * <p>内核（{@code core.SimContext} / {@code core.SimEngine}）只按本契约驱动第 4~6 步、
 * 采集输出与指标，不再 import {@code com.masonfire.agent} 任何类型。领域侧接口
 * {@code agent.AgentModule} 继承本接口，在其上追加返回领域类型的扩展点
 * （{@code metrics()} 返回 {@code AgentMetrics}、{@code optionSpecs()} 返回 {@code AgentOptionSpec}）。
 *
 * <p>这里只收：内核直接调用的生命周期方法，以及应用层（Web 面板）需要、且不涉及任何领域类型的
 * 自述/查询方法（{@code moduleInfo}/{@code consumesGuidance}/{@code knowledgeLevel}/
 * {@code applyOption}/{@code optionValue}）——它们同样属于「模块能说自己什么」的中立能力。
 */
public interface AgentModule {

    /** 稳定模块标识，写入 RunManifest。 */
    String id();

    /** 稳定版本号，写入 RunManifest；与加载期的 API 版本兼容性校验由注册表负责。 */
    String version();

    void init(AgentModuleConfig cfg, SimContext ctx) throws ConfigException, SimException;

    /**
     * 每仿真步执行一次：内部完成感知→决策→移动（PRD §6.2.7 第 4~6 步）。
     * 抛 {@link SimException} 时由内核记录 SIM-002 并隔离，不崩溃。
     */
    void step(SimContext ctx, double dt) throws SimException;

    /** 采集当前帧所有 Agent 状态快照；无 Agent 时返回空帧列表。 */
    AgentOutput collectOutput();

    void shutdown();

    /**
     * FR-15 AC-15-03：救援队首次到达目标的时间（s）；未启用救援队或尚未到达返回 -1。
     *
     * <p>默认实现返回 -1（无救援队能力），不构成对既有模块的破坏性变更。
     */
    default double rescueArrivalTime() {
        return -1.0;
    }

    /**
     * §6.2.8 规则 1：所有 Agent 是否均已进入终态（evacuated / incapacitated）。
     * 默认返回 false（无 Agent 能力），由模块自行实现。
     */
    default boolean allAgentsTerminal() {
        return false;
    }

    /**
     * V1.1：当前运行是否启用出口通行约束（出口吞吐由比流量 × 出口宽度决定）。
     *
     * <p>默认 false（V1.0 语义：出口 cell 容量节流）。内核据此写入
     * {@code RunManifest.exitFlow}，使指标可追溯到语义；不覆写即保持旧行为描述。
     */
    default boolean exitFlowActive() {
        return false;
    }

    /**
     * §9 指标字典的中立快照（{@code analysis.MetricSnapshot}）；返回 null 表示该模块不提供
     * （指标按 N/A 处理）。
     *
     * <p>领域侧（{@code agent.AgentModule}）的默认实现把 {@code metrics()} 的领域对象翻译为
     * 本快照（状态码 → 「失能 / stuck」布尔数组的翻译留在领域侧）。
     */
    default com.masonfire.analysis.MetricSnapshot metricSnapshot() {
        return null;
    }

    /**
     * 模块自述的运行期信息（可调参数、内部统计），供 Web 面板展示；默认空表。
     *
     * <p>只读快照，不参与输出契约；键名由各模块自定义。
     */
    default java.util.Map<String, Object> moduleInfo() {
        return java.util.Collections.emptyMap();
    }

    /**
     * 是否消费运行期「指挥广播」（{@link SimContext#guidanceExit}）。
     *
     * <p>默认 false：默认模块对指挥信息无感，保证不开广播时任何模块的数值逐位不变；
     * {@code coordinated} 覆写为 true，把广播当作一条高权威度信息、仍受自身信任阈值约束。
     * 前端据此决定「指挥面板」是否对当前模块生效。
     */
    default boolean consumesGuidance() {
        return false;
    }

    /**
     * 单个 Agent 对出口的认知等级，用于前端空间着色（「谁已经知道该往哪走」）。
     *
     * <ul>
     *   <li>{@code -1}：未知 / 模块不提供（默认即此值，前端按普通颜色画）</li>
     *   <li>{@code 0}：知道至少一个可用出口（通过同伴或观察获得）</li>
     *   <li>{@code 1}：知道且采信了指挥广播指定的出口</li>
     * </ul>
     *
     * <p>只读查询，不改变任何行为；未知 agentId 必须返回 -1 而不是抛异常。
     */
    default int knowledgeLevel(String agentId) {
        return -1;
    }

    /**
     * 运行中热改一个参数（不重建、不清零）。
     *
     * <p>只有参数自述里标了 {@code hot} 的项允许走这条路；调用方（{@code /reconfigure}
     * 的 hot 分支）已按 spec 校验过取值，实现方只需落值并处理自身的结构约束。
     *
     * @return true = 已生效；false = 本模块不支持热改
     */
    default boolean applyOption(String key, String value) {
        return false;
    }

    /**
     * 回报某个可调参数当前的生效值（供热改响应给出准确的 {@code previous}）。
     *
     * @return 当前值字符串；未声明或不提供返回 null
     */
    default String optionValue(String key) {
        return null;
    }
}