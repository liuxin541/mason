package com.masonfire.agent;

import com.masonfire.config.ConfigException;
import com.masonfire.config.SimException;
import com.masonfire.core.SimContext;

/**
 * 智能体模块接口（PRD-PROD v2.6 §6.2 / docs/spec/agent-module.md §1）。
 *
 * <p>真实行为模型与 Mock 均实现本接口；Mock 用于契约测试与回归。
 * 模块仅负责智能体行为，不持有仿真内核状态，异常由内核隔离（SIM-002）。
 */
public interface AgentModule {

    /** 稳定模块标识，写入 RunManifest。 */
    String id();

    /** 稳定版本号，写入 RunManifest；与 {@link AgentModuleRegistry#API_VERSION} 兼容性由加载期校验。 */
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

    /** §9 指标字典原始数据快照；返回 null 表示该模块不提供（指标按 N/A 处理）。 */
    default AgentMetrics metrics() {
        return null;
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

    /**
     * 运行中热改一个参数（不重建、不清零）。
     *
     * <p>只有 {@link AgentOptionSpec#hot()} 为真的参数允许走这条路；调用方（{@code /reconfigure}
     * 的 hot 分支）已按 spec 校验过取值，实现方只需落值并处理自身的结构约束。
     *
     * <p>默认返回 {@code false}（不支持热改），保证不实现该方法的模块行为不变。
     *
     * @return true = 已生效；false = 本模块不支持热改
     */
    default boolean applyOption(String key, String value) {
        return false;
    }

    /**
     * 回报某个可调参数当前的生效值（供热改响应给出准确的 {@code previous}）。
     *
     * <p>默认返回 null（不提供），调用方回退到 spec 默认值。
     *
     * @return 当前值字符串；未声明或不提供返回 null
     */
    default String optionValue(String key) {
        return null;
    }
}
