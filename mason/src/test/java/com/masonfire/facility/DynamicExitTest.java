package com.masonfire.facility;

import com.masonfire.spi.AgentContext;

import com.masonfire.TestFixtures;
import com.masonfire.config.ScenarioConfig;
import com.masonfire.core.SimContext;
import com.masonfire.core.SimEngine;
import com.masonfire.grid.Grid2D;
import com.masonfire.output.RunManifest;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * FR-14 窗户逃生/破拆与动态出口闭环：
 * 破拆计时（AC-14-02）、动态出口注册（AC-14-01）、maxExits/内存预算（AC-14-04/05）、
 * 关闭出口改 cellType（AC-14-07）、出口数变化写 manifest 与 agent_reroute 事件（AC-14-06/07）。
 */
class DynamicExitTest {

    @TempDir
    Path tmp;

    private SimContext ctx(int nx, int ny, Consumer<ScenarioConfig> tweak) throws Exception {
        ScenarioConfig cfg = TestFixtures.config(nx, ny, 0.0, "simplified-v1");
        ScenarioConfig.Exit e = new ScenarioConfig.Exit();
        e.exitId = "e1";
        e.width = 1.0;
        e.cells = new ArrayList<int[]>();
        e.cells.add(new int[]{nx - 1, ny / 2});
        cfg.exits.add(e);
        cfg.simulation.maxSteps = 20;
        if (tweak != null) {
            tweak.accept(cfg);
        }
        return com.masonfire.app.Bootstrap.create(cfg, tmp.resolve("out"), "t", tmp.resolve("logs"));
    }

    private static ScenarioConfig.Facility window(int ix, int iy, double breachSeconds) {
        ScenarioConfig.Facility f = new ScenarioConfig.Facility();
        f.type = "window";
        f.facilityId = "win-1";
        f.cell = new int[]{ix, iy};
        f.enabled = true;
        f.magnitude = 1.5;      // 可开启宽度 1.5 m
        f.breachSeconds = breachSeconds;
        return f;
    }

    private static AgentContext agentOn(int cell) {
        return new AgentContext() {
            @Override
            public int agentCount() {
                return 1;
            }

            @Override
            public int cellOf(int agent) {
                return agent == 0 ? cell : -1;
            }

            @Override
            public boolean isActive(int agent) {
                return agent == 0;
            }

            @Override
            public double smokeExposureOf(int agent) {
                return 0.0;
            }

            @Override
            public String agentIdOf(int agent) {
                return "agent-0000";
            }
        };
    }

    @Test
    @DisplayName("AC-14-01/02: 破拆完成后注册动态出口，破拆耗时进入指标")
    void windowOpensDynamicExitAfterBreach() throws Exception {
        try (SimContext ctx = ctx(10, 10, cfg -> cfg.facilities.add(window(5, 5, 0.5)))) {
            FacilityRegistry reg = new FacilityRegistry(ctx.config, ctx);
            WindowPlugin p = (WindowPlugin) reg.plugins().get(0);
            int cell = ctx.grid.index(5, 5);
            int exitsBefore = WindowPlugin.countActiveExits(ctx.grid);

            double time = 0.0;
            for (int step = 1; step <= 6; step++) {
                time = step * 0.1;
                reg.update(new FacilityContext(ctx, agentOn(cell), step, time), 0.1);
            }

            assertTrue(p.isOpened(), "破拆 0.5s 后窗户应开启");
            assertEquals(Grid2D.EXIT, ctx.grid.cellTypeAt(cell), "窗户 cell 应转为出口");
            assertEquals("win-1", ctx.grid.exitIdAt(cell));
            assertEquals(exitsBefore + 1, WindowPlugin.countActiveExits(ctx.grid));
            assertTrue(reg.hasPendingExitChange(), "开启动态出口须触发重算标记");
            assertEquals(0.5, p.breachElapsedSeconds(), 1e-9);

            reg.writeMetrics(ctx.runWriter);
            @SuppressWarnings("unchecked")
            Map<String, Object> breach =
                    (Map<String, Object>) ctx.runWriter.metrics().get("facility_breach_time");
            assertNotNull(breach);
            assertEquals(0.5, ((Number) breach.get("win-1")).doubleValue(), 1e-9);

            ScenarioConfig.Exit added = ctx.config.exits.get(ctx.config.exits.size() - 1);
            assertEquals("win-1", added.exitId);
            assertEquals(1.5, added.width, 1e-9);
        }
    }

    @Test
    @DisplayName("AC-14-04: 动态出口超 maxExits → CFG-011，窗户保持不可用")
    void dynamicExitRespectsMaxExits() throws Exception {
        try (SimContext ctx = ctx(10, 10, cfg -> {
            cfg.simulation.maxExits = 1; // 已有 1 个出口，再加即超限
            cfg.facilities.add(window(5, 5, 0.0));
        })) {
            FacilityRegistry reg = new FacilityRegistry(ctx.config, ctx);
            WindowPlugin p = (WindowPlugin) reg.plugins().get(0);
            int cell = ctx.grid.index(5, 5);

            reg.update(new FacilityContext(ctx, agentOn(cell), 1, 0.1), 0.1);

            assertFalse(p.isOpened(), "超 maxExits 时窗户保持不可用");
            assertFalse(p.enabled(), "设施被隔离禁用");
            assertEquals(Grid2D.FLOOR, ctx.grid.cellTypeAt(cell));
            assertTrue(ctx.manifest.errorCodes.contains("CFG-011"));
        }
    }

    @Test
    @DisplayName("AC-14-05: 流场内存投影超预算 → CFG-012，窗户保持不可用")
    void dynamicExitRespectsMemoryBudget() throws Exception {
        try (SimContext ctx = ctx(10, 10, cfg -> {
            cfg.simulation.flowfieldMemoryBudgetMB = 0;
            cfg.facilities.add(window(5, 5, 0.0));
        })) {
            FacilityRegistry reg = new FacilityRegistry(ctx.config, ctx);
            WindowPlugin p = (WindowPlugin) reg.plugins().get(0);
            reg.update(new FacilityContext(ctx, agentOn(ctx.grid.index(5, 5)), 1, 0.1), 0.1);

            assertFalse(p.isOpened());
            assertTrue(ctx.manifest.errorCodes.contains("CFG-012"));
        }
    }

    @Test
    @DisplayName("AC-14-07: 关闭出口时 cellType 改 impassable 并清除 exitId")
    void closingExitMakesCellImpassable() throws Exception {
        try (SimContext ctx = ctx(10, 10, cfg -> {
            ScenarioConfig.Facility f = new ScenarioConfig.Facility();
            f.type = "exit-blocker";
            f.facilityId = "blk-1";
            f.cell = new int[]{9, 5};
            f.enabled = true;
            f.activationTime = 0.5;
            cfg.facilities.add(f);
        })) {
            FacilityRegistry reg = new FacilityRegistry(ctx.config, ctx);
            ExitBlockerPlugin p = (ExitBlockerPlugin) reg.plugins().get(0);
            int cell = ctx.grid.index(9, 5);
            assertEquals(Grid2D.EXIT, ctx.grid.cellTypeAt(cell));

            reg.update(new FacilityContext(ctx, AgentContext.EMPTY, 1, 0.1), 0.1);
            assertFalse(p.isClosed(), "未到 activationTime 不应关闭");

            reg.update(new FacilityContext(ctx, AgentContext.EMPTY, 6, 0.6), 0.1);
            assertTrue(p.isClosed());
            assertEquals(Grid2D.IMPASSABLE, ctx.grid.cellTypeAt(cell));
            assertEquals(-1, ctx.grid.exitIndexAt(cell));
            assertTrue(reg.hasPendingExitChange());
        }
    }

    @Test
    @DisplayName("AC-14-06/07: 端到端——动态出口触发重算、写 agent_reroute 与 manifest 出口数")
    void dynamicExitEndToEndWritesManifestAndEvent() throws Exception {
        ScenarioConfig cfg = TestFixtures.config(12, 12, 0.0, "simplified-v1");
        ScenarioConfig.Exit e = new ScenarioConfig.Exit();
        e.exitId = "e1";
        e.width = 1.0;
        e.cells = new ArrayList<int[]>();
        e.cells.add(new int[]{11, 6});
        cfg.exits.add(e);

        ScenarioConfig.Facility w = window(5, 5, 0.0);
        cfg.facilities.add(w);

        cfg.agents.count = 1;
        cfg.agents.moduleId = "default";
        cfg.agents.moduleVersion = null;
        cfg.agents.spawnMode = "explicit";
        cfg.agents.spawnCells = new ArrayList<int[]>();
        cfg.agents.spawnCells.add(new int[]{5, 5});
        cfg.simulation.maxSteps = 10;

        try (SimContext ctx = com.masonfire.app.Bootstrap.create(cfg, tmp.resolve("out"), "e2e", tmp.resolve("logs"))) {
            RunManifest m = new SimEngine(ctx).run();
            assertEquals(1, m.exitCountInitial);
            assertEquals(2, m.exitCountFinal, "窗户开启后出口数应 +1");
            assertTrue(m.errorCodes.isEmpty(), "不应有错误码: " + m.errorCodes);

            int reroute = 0;
            for (Map<String, Object> row : ctx.runWriter.events()) {
                if ("agent_reroute".equals(row.get("eventType"))) {
                    reroute++;
                }
            }
            assertTrue(reroute >= 1, "出口变化须写 agent_reroute 事件");
        }
    }
}
