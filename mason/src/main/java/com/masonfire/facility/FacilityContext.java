package com.masonfire.facility;

import com.masonfire.spi.AgentContext;

import com.masonfire.core.SimContext;

/**
 * 设施每步更新上下文。
 *
 * <p>相对 docs/spec/facility-plugin.md §2 的 {@code update(SimContext, double)}，本类额外携带
 * 智能体视图与本步事件/状态回调——因为 PRD §6.2.7 第 3 步（设施更新）必须先于第 4~6 步
 * （Agent 感知/决策/移动）看到 Agent 位置，而 {@link SimContext} 本身不持有 Agent 状态。
 * spec 已同步为该签名。
 */
public final class FacilityContext {

    public final SimContext sim;
    public final AgentContext agents;
    public final int step;
    public final double time;

    public FacilityContext(SimContext sim, AgentContext agents, int step, double time) {
        this.sim = sim;
        this.agents = agents;
        this.step = step;
        this.time = time;
    }
}
