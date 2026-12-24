package com.masonfire.spi;

/**
 * 设施插件可见的智能体只读视图（docs/spec/facility-plugin.md §2 {@code AgentContext}）。
 *
 * <p>V1.2：接口本身搬到中性契约包 {@code spi}，使 {@code core.SimContext} 可以持有
 * {@code agentView} 字段而不 import 设施领域包；实现仍由智能体模块在 init 期注册到
 * {@link com.masonfire.core.SimContext#agentView}。
 *
 * <p>插件不得修改智能体状态，只能查询；实现由智能体模块在 init 期注册到
 * {@link com.masonfire.core.SimContext#agentView}。
 */
public interface AgentContext {

    /** 智能体总数。 */
    int agentCount();

    /** 第 i 个智能体所在 cell 的一维索引；未知返回 -1。 */
    int cellOf(int agent);

    /** 该智能体是否处于可行动状态（非终态）。 */
    boolean isActive(int agent);

    /** 累计烟气暴露 ppm·s。 */
    double smokeExposureOf(int agent);

    /** 智能体标识（agent-0000 形式）。 */
    String agentIdOf(int agent);

    /** 空视图：无智能体时使用。 */
    AgentContext EMPTY = new AgentContext() {
        @Override
        public int agentCount() {
            return 0;
        }

        @Override
        public int cellOf(int agent) {
            return -1;
        }

        @Override
        public boolean isActive(int agent) {
            return false;
        }

        @Override
        public double smokeExposureOf(int agent) {
            return 0.0;
        }

        @Override
        public String agentIdOf(int agent) {
            return "agent-" + agent;
        }
    };
}