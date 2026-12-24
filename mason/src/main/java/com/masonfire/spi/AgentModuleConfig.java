package com.masonfire.spi;

import com.masonfire.config.ScenarioConfig;

/**
 * 传入 {@link AgentModule#init} 的配置子集（docs/spec/agent-module.md）。
 *
 * <p>仅持有模块所需的 behavior / pathing / agents / 几何，避免模块直接依赖整份
 * ScenarioConfig，降低耦合，便于契约测试独立构造。V1.2：与 {@link AgentModule} 一并搬到中立契约包，
 * 内核（{@code SimEngine.init()}）可构造它而不 import {@code com.masonfire.agent}。
 */
public class AgentModuleConfig {

    public final int nx;
    public final int ny;
    public final ScenarioConfig.Behavior behavior;
    public final ScenarioConfig.Pathing pathing;
    public final ScenarioConfig.Agents agents;
    public final java.util.List<ScenarioConfig.Exit> exits;

    public AgentModuleConfig(ScenarioConfig c) {
        this.nx = (c.grid == null || c.grid.nx == null) ? 0 : c.grid.nx;
        this.ny = (c.grid == null || c.grid.ny == null) ? 0 : c.grid.ny;
        this.behavior = c.behavior;
        this.pathing = c.pathing;
        this.agents = c.agents;
        this.exits = c.exits;
    }
}