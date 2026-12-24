package com.masonfire.facility;

import com.masonfire.spi.AgentContext;

import com.masonfire.TestFixtures;
import com.masonfire.config.ScenarioConfig;
import com.masonfire.core.SimContext;
import com.masonfire.grid.Grid2D;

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
 * FR-13 设施插件：契约（单位白名单）、extinguish 效果（AC-13-04/05）、异常隔离（AC-13-02）、
 * 指标输出（AC-13-03）。
 */
class FacilityPluginTest {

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

    private static ScenarioConfig.Facility facility(String type, String id, int ix, int iy) {
        ScenarioConfig.Facility f = new ScenarioConfig.Facility();
        f.type = type;
        f.facilityId = id;
        f.cell = new int[]{ix, iy};
        f.enabled = true;
        return f;
    }

    private static List<Map<String, Object>> eventsOf(SimContext ctx, String type) {
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>();
        for (Map<String, Object> row : ctx.runWriter.events()) {
            if (type.equals(row.get("eventType"))) {
                out.add(row);
            }
        }
        return out;
    }

    @Test
    @DisplayName("AC-13-05: extinguish 的 magnitudeUnit 非 kW → CFG-008")
    void extinguishRejectsNonKwUnit() throws Exception {
        try (SimContext ctx = ctx(10, 10, null)) {
            ScenarioConfig.Facility f = facility("hydrant", "h1", 4, 4);
            f.magnitudeUnit = "m";
            f.magnitude = 50.0;
            FacilitySpec spec = FacilitySpec.from(f, FacilityType.of(f.type), ctx.grid);
            HydrantPlugin p = new HydrantPlugin();
            PluginException e = assertThrows(PluginException.class, () -> p.init(spec, ctx));
            assertEquals("CFG-008", e.getErrorCode());
        }
    }

    @Test
    @DisplayName("AC-13-04/05: extinguish 衰减 fireIntensity、清除 fireBlocked、不改 cellType")
    void extinguishClearsBlockAndKeepsCellType() throws Exception {
        try (SimContext ctx = ctx(10, 10, null)) {
            ScenarioConfig.Facility f = facility("hydrant", "h1", 4, 4);
            f.magnitude = 900.0; // kW
            f.range = 1;
            FacilitySpec spec = FacilitySpec.from(f, FacilityType.of(f.type), ctx.grid);
            HydrantPlugin p = new HydrantPlugin();
            p.init(spec, ctx);

            int center = ctx.grid.index(4, 4);
            int neighbour = ctx.grid.index(5, 4);
            ctx.fire.intensity()[center] = 0.9f;
            ctx.fire.intensity()[neighbour] = 0.8f;
            ctx.fire.step(0, 0.0);
            assertTrue(ctx.grid.isFireBlocked(center), "初始应因强度 ≥ 阈值被阻断");
            byte typeBefore = ctx.grid.cellTypeAt(center);

            AgentContext agents = agentAt(ctx.grid, center);
            p.update(new FacilityContext(ctx, agents, 1, 0.1), 0.1);

            assertTrue(ctx.fire.intensity()[center] < 0.9f, "fireIntensity 应被衰减");
            assertFalse(ctx.grid.isFireBlocked(center), "低于阈值后阻断应清除");
            assertEquals(typeBefore, ctx.grid.cellTypeAt(center), "cellType 不得被设施改写");
            assertEquals(1, p.usedCount());
            assertEquals(1, eventsOf(ctx, "facility_used").size());
            // 范围 1 覆盖 center(d0, 0.9→0.0) 与 neighbour(d1, 0.8→0.35)，两者均跌破阈值 → 2 条阻断清除
            assertEquals(2, ctx.pendingFireBlockChanges.size(), "清除的阻断须交给内核写事件并触发重算");
        }
    }

    @Test
    @DisplayName("AC-13-02: 单个插件 init 失败不影响其他设施，并记录 facility_failed 与错误码")
    void pluginFailureIsIsolated() throws Exception {
        try (SimContext ctx = ctx(10, 10, cfg -> {
            ScenarioConfig.Facility bad = facility("hydrant", "bad", 3, 3);
            bad.magnitudeUnit = "person_per_s";
            bad.magnitude = 10.0;
            cfg.facilities.add(bad);
            ScenarioConfig.Facility good = facility("hydrant", "good", 6, 6);
            good.magnitude = 100.0;
            cfg.facilities.add(good);
        })) {
            FacilityRegistry reg = new FacilityRegistry(ctx.config, ctx);
            assertFalse(reg.isEnabled("bad"), "非法单位设施应被禁用");
            assertTrue(reg.isEnabled("good"), "其他设施必须继续可用");
            assertEquals("CFG-008", reg.disabledReasons().get("bad"));
            assertTrue(ctx.manifest.errorCodes.contains("CFG-008"));
            assertEquals(1, eventsOf(ctx, "facility_failed").size());
        }
    }

    @Test
    @DisplayName("AC-13-01/03: 启用状态可查询，facility_usage 进入输出")
    void usageMetricReflectsEnabledAndUsed() throws Exception {
        try (SimContext ctx = ctx(10, 10, cfg -> {
            ScenarioConfig.Facility f = facility("hydrant", "h1", 4, 4);
            f.magnitude = 500.0;
            cfg.facilities.add(f);
            ScenarioConfig.Facility off = facility("hydrant", "off", 7, 7);
            off.enabled = false;
            cfg.facilities.add(off);
        })) {
            FacilityRegistry reg = new FacilityRegistry(ctx.config, ctx);
            assertTrue(reg.isEnabled("h1"));
            assertFalse(reg.isEnabled("off"), "enabled=false 的设施状态可查询且不参与效果");

            int center = ctx.grid.index(4, 4);
            ctx.fire.intensity()[center] = 0.9f;
            ctx.fire.step(0, 0.0);
            reg.update(new FacilityContext(ctx, agentAt(ctx.grid, center), 1, 0.1), 0.1);
            reg.writeMetrics(ctx.runWriter);

            @SuppressWarnings("unchecked")
            Map<String, Object> usage = (Map<String, Object>) ctx.runWriter.metrics().get("facility_usage");
            assertNotNull(usage);
            assertEquals(100.0, ((Number) usage.get("h1")).doubleValue(), 1e-9);
            assertEquals(0.0, ((Number) usage.get("off")).doubleValue(), 1e-9);
        }
    }

    /** 单 Agent 视图，把 agent-0000 放在指定 cell。 */
    private static AgentContext agentAt(Grid2D grid, int cell) {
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
}
