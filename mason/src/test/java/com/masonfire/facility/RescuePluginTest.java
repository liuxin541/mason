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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * FR-15 救援队契约位（RescuePlugin，此前 0% 覆盖）。
 * 覆盖：init 单位校验（CFG-008）、update 对 rescue- 智能体的计数与事件、对非救援/错位的忽略、
 * queryEffect(guide)、disable 后停止计数、不可变契约（exitChange/breach/available）。
 */
class RescuePluginTest {

    @TempDir
    Path tmp;

    private SimContext ctx() throws Exception {
        ScenarioConfig cfg = TestFixtures.config(10, 10, 0.0, "simplified-v1");
        ScenarioConfig.Exit e = new ScenarioConfig.Exit();
        e.exitId = "e1";
        e.width = 1.0;
        e.cells = new ArrayList<int[]>();
        e.cells.add(new int[]{9, 5});
        cfg.exits.add(e);
        cfg.simulation.maxSteps = 20;
        return com.masonfire.app.Bootstrap.create(cfg, tmp.resolve("out"), "t", tmp.resolve("logs"));
    }

    private ScenarioConfig.Facility rescueFacility(int ix, int iy, String unit) {
        ScenarioConfig.Facility f = new ScenarioConfig.Facility();
        f.type = "rescue";
        f.facilityId = "r1";
        f.cell = new int[]{ix, iy};
        f.enabled = true;
        f.magnitudeUnit = unit;
        f.magnitude = 1.0;
        f.range = 2.0;
        return f;
    }

    /** 单智能体视图：把指定 id 放在 cell。 */
    private AgentContext agentAt(int cell, String id) {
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
                return id;
            }
        };
    }

    @Test
    @DisplayName("init：magnitudeUnit 非 person_per_s → CFG-008")
    void initRejectsNonPersonPerSUnit() throws Exception {
        try (SimContext ctx = ctx()) {
            ScenarioConfig.Facility f = rescueFacility(4, 4, "kW");
            FacilitySpec spec = FacilitySpec.from(f, FacilityType.of(f.type), ctx.grid);
            RescuePlugin p = new RescuePlugin();
            PluginException ex = assertThrows(PluginException.class, () -> p.init(spec, ctx));
            assertEquals("CFG-008", ex.getErrorCode());
        }
    }

    @Test
    @DisplayName("update：位于设施 cell 的 rescue- 智能体被计数并触发 facility_used(guide)")
    void countsRescueAgentAtCell() throws Exception {
        try (SimContext ctx = ctx()) {
            ScenarioConfig.Facility f = rescueFacility(4, 4, "person_per_s");
            FacilitySpec spec = FacilitySpec.from(f, FacilityType.of(f.type), ctx.grid);
            RescuePlugin p = new RescuePlugin();
            p.init(spec, ctx);

            int cell = ctx.grid.index(4, 4);
            p.update(new FacilityContext(ctx, agentAt(cell, "rescue-0000"), 1, 0.0), 0.1);

            assertEquals(1, p.usedCount());
            List<Map<String, Object>> ev = eventsOf(ctx, "facility_used");
            assertEquals(1, ev.size());
            assertEquals("guide", ev.get(0).get("effectType"));
            assertEquals("r1", ev.get(0).get("facilityId"));
        }
    }

    @Test
    @DisplayName("update：非救援智能体 / rescue- 但错位 → 均忽略不计数")
    void ignoresNonRescueAndWrongCell() throws Exception {
        try (SimContext ctx = ctx()) {
            ScenarioConfig.Facility f = rescueFacility(4, 4, "person_per_s");
            FacilitySpec spec = FacilitySpec.from(f, FacilityType.of(f.type), ctx.grid);
            RescuePlugin p = new RescuePlugin();
            p.init(spec, ctx);

            // 平民恰在设施 cell：忽略
            p.update(new FacilityContext(ctx, agentAt(ctx.grid.index(4, 4), "agent-0000"), 1, 0.0), 0.1);
            assertEquals(0, p.usedCount());
            // rescue- 但不在该 cell：忽略
            p.update(new FacilityContext(ctx, agentAt(ctx.grid.index(1, 1), "rescue-0000"), 1, 0.0), 0.1);
            assertEquals(0, p.usedCount());
            assertTrue(eventsOf(ctx, "facility_used").isEmpty());
        }
    }

    @Test
    @DisplayName("queryEffect：返回 guide 且 active，单位正确")
    void queryEffectGuideActive() throws Exception {
        try (SimContext ctx = ctx()) {
            ScenarioConfig.Facility f = rescueFacility(4, 4, "person_per_s");
            FacilitySpec spec = FacilitySpec.from(f, FacilityType.of(f.type), ctx.grid);
            RescuePlugin p = new RescuePlugin();
            p.init(spec, ctx);
            FacilityEffect eff = p.queryEffect(null);
            assertTrue(eff.isGuide());
            assertTrue(eff.active);
            assertEquals("person_per_s", eff.magnitudeUnit);
        }
    }

    @Test
    @DisplayName("disable：禁用后不再计数")
    void disableStopsCounting() throws Exception {
        try (SimContext ctx = ctx()) {
            ScenarioConfig.Facility f = rescueFacility(4, 4, "person_per_s");
            FacilitySpec spec = FacilitySpec.from(f, FacilityType.of(f.type), ctx.grid);
            RescuePlugin p = new RescuePlugin();
            p.init(spec, ctx);
            p.disable("test");
            assertFalse(p.enabled());
            p.update(new FacilityContext(ctx, agentAt(ctx.grid.index(4, 4), "rescue-0000"), 1, 0.0), 0.1);
            assertEquals(0, p.usedCount());
        }
    }

    @Test
    @DisplayName("不可变契约：exitChange/breach/available 均固定")
    void immutabilityContract() throws Exception {
        try (SimContext ctx = ctx()) {
            ScenarioConfig.Facility f = rescueFacility(4, 4, "person_per_s");
            FacilitySpec spec = FacilitySpec.from(f, FacilityType.of(f.type), ctx.grid);
            RescuePlugin p = new RescuePlugin();
            p.init(spec, ctx);
            assertFalse(p.exitChangePending());
            p.clearExitChange(); // 无副作用
            assertFalse(p.exitChangePending());
            assertEquals(0.0, p.breachElapsedSeconds(), 1e-9);
            assertEquals(1, p.availableCount());
            assertTrue(p.type() == FacilityType.RESCUE);
        }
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
}
