package com.masonfire.agent;

import com.masonfire.spi.AgentOutput;
import com.masonfire.spi.AgentModuleConfig;

import com.masonfire.config.ConfigException;
import com.masonfire.config.SimException;
import com.masonfire.core.SimContext;

/**
 * 占位 Mock 模块（AC-07-01）。不移动任何 Agent，仅满足接口契约，
 * 供集成与回归测试在无真实行为模型时驱动仿真内核。
 */
public class MockAgentModule implements AgentModule {

    private boolean initialized;
    private int stepCalls;
    private boolean shutDown;

    @Override
    public String id() {
        return "mock";
    }

    @Override
    public String version() {
        return "0.1.0";
    }

    @Override
    public void init(AgentModuleConfig cfg, SimContext ctx) throws ConfigException, SimException {
        this.initialized = true;
    }

    @Override
    public void step(SimContext ctx, double dt) throws SimException {
        stepCalls++;
    }

    @Override
    public AgentOutput collectOutput() {
        return new AgentOutput(); // 无 Agent，返回空帧
    }

    @Override
    public void shutdown() {
        this.shutDown = true;
    }

    // ---- 仅供测试的观测 accessor ----

    public boolean isInitialized() {
        return initialized;
    }

    public int stepCalls() {
        return stepCalls;
    }

    public boolean isShutDown() {
        return shutDown;
    }
}
