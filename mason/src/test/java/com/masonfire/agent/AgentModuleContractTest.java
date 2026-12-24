package com.masonfire.agent;

import com.masonfire.spi.AgentOutput;
import com.masonfire.spi.AgentModuleConfig;

import com.masonfire.config.ConfigException;
import com.masonfire.config.ScenarioConfig;
import com.masonfire.config.SimException;
import com.masonfire.core.SimContext;
import com.masonfire.core.SimEngine;
import com.masonfire.output.RunManifest;
import com.masonfire.TestFixtures;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * V0.2 Phase 1 契约测试（PRD FR-07 / AC-07-01~05 / TC-CT-011~015）：
 * Mock 启停、异常隔离 SIM-002、版本写入 manifest、模块缺失 MOD-001、非整数位置 MOD-003。
 */
public class AgentModuleContractTest {

    private static final Path OUT = Path.of("target", "test-runs");
    private static final Path LOG = Path.of("target", "test-logs");

    // ---- TC-CT-011 / AC-07-01：Mock 模块完成启动/步进/停止 ----

    @Test
    public void mockInitStepShutdown() throws Exception {
        MockAgentModule m = new MockAgentModule();
        assertTrue(m.id().equals("mock"));
        assertDoesNotThrow(() -> m.init(new AgentModuleConfig(TestFixtures.config(10, 10, 0.0, "simplified-v1")), null));
        assertTrue(m.isInitialized());
        assertDoesNotThrow(() -> m.step(null, 0.1));
        assertTrue(m.stepCalls() >= 1, "step should be invoked");
        assertDoesNotThrow(m::shutdown);
        assertTrue(m.isShutDown());
    }

    // ---- TC-CT-012 / AC-07-02：模块抛异常内核不崩溃，记录 SIM-002 ----

    @Test
    public void moduleExceptionIsolatedAsSim002() throws Exception {
        AgentModuleRegistry.register("throwing", ThrowingAgentModule::new);
        ScenarioConfig c = TestFixtures.config(10, 10, 0.0, "simplified-v1");
        c.agents.moduleId = "throwing";
        try (SimContext ctx = com.masonfire.app.Bootstrap.create(c, OUT, "ct012", LOG)) {
            SimEngine engine = new SimEngine(ctx);
            RunManifest m = engine.run();
            assertEquals("aborted", m.simulationStatus);
            assertTrue(m.errorCodes.contains("SIM-002"), "expected SIM-002 in " + m.errorCodes);
            assertEquals(1, m.exitCode);
        }
    }

    // ---- TC-CT-013 / AC-07-03：模块版本写入 manifest ----

    @Test
    public void moduleVersionWrittenToManifest() throws Exception {
        ScenarioConfig c = TestFixtures.config(10, 10, 0.0, "simplified-v1");
        c.agents.moduleId = "mock";
        c.agents.moduleVersion = "0.1.0";
        try (SimContext ctx = com.masonfire.app.Bootstrap.create(c, OUT, "ct013", LOG)) {
            assertEquals("mock", ctx.manifest.agentModuleId);
            assertEquals("0.1.0", ctx.manifest.agentModuleVersion);
        }
    }

    // ---- TC-CT-014 / AC-07-04：模块缺失返回 MOD-001 ----

    @Test
    public void missingModuleReturnsMod001() {
        ConfigException ex = assertThrows(ConfigException.class,
                () -> AgentModuleRegistry.load("no-such-module", null));
        assertEquals("MOD-001", ex.code());
    }

    // ---- TC-CT-015 / AC-07-05：非整数/越界位置返回 MOD-003 ----

    @Test
    public void nonIntegerCellReturnsMod003() throws Exception {
        AgentModuleRegistry.register("badcell", BadCellAgentModule::new);
        ScenarioConfig c = TestFixtures.config(10, 10, 0.0, "simplified-v1");
        c.agents.moduleId = "badcell";
        try (SimContext ctx = com.masonfire.app.Bootstrap.create(c, OUT, "ct015", LOG)) {
            SimEngine engine = new SimEngine(ctx);
            RunManifest m = engine.run();
            assertTrue(m.errorCodes.contains("MOD-003"), "expected MOD-003 in " + m.errorCodes);
        }
    }

    // ---- 测试用模块 ----

    /** step 抛 SimException，验证内核 SIM-002 隔离。 */
    public static final class ThrowingAgentModule implements AgentModule {
        @Override
        public String id() {
            return "throwing";
        }

        @Override
        public String version() {
            return "0.1.0";
        }

        @Override
        public void init(AgentModuleConfig cfg, SimContext ctx) {
            // ok
        }

        @Override
        public void step(SimContext ctx, double dt) throws SimException {
            throw new SimException("SIM-002", "mock step failure");
        }

        @Override
        public AgentOutput collectOutput() {
            return new AgentOutput();
        }

        @Override
        public void shutdown() {
            // ok
        }
    }

    /** collectOutput 返回越界 cell，验证 MOD-003 校验。 */
    public static final class BadCellAgentModule implements AgentModule {
        @Override
        public String id() {
            return "badcell";
        }

        @Override
        public String version() {
            return "0.1.0";
        }

        @Override
        public void init(AgentModuleConfig cfg, SimContext ctx) {
            // ok
        }

        @Override
        public void step(SimContext ctx, double dt) {
            // ok
        }

        @Override
        public AgentOutput collectOutput() {
            AgentOutput out = new AgentOutput();
            AgentOutput.AgentFrame f = new AgentOutput.AgentFrame();
            f.agentId = "agent-0000";
            f.cell = new int[]{-1, -1}; // 越界 → MOD-003
            out.frames.add(f);
            return out;
        }

        @Override
        public void shutdown() {
            // ok
        }
    }
}
