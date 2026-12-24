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
 * FR-14 反向用例：预设关闭出口（ExitBlockerPlugin，此前 61.8% 覆盖）。
 * 覆盖：init 非出口 cell → CFG-001；到达 activationTime 关闭出口并触发 facility_used(close) +
 * exitChangePending；激活前 no-op；queryEffect 恒 inactive；第二次关闭（出口已被外部关闭）→ SIM-002 防御分支。
 */
class ExitBlockerPluginTest {

    @TempDir
    Path tmp;

    private SimContext ctx(int ex, int ey) throws Exception {
        ScenarioConfig cfg = TestFixtures.config(10, 10, 0.0, "simplified-v1");
        ScenarioConfig.Exit e = new ScenarioConfig.Exit();
        e.exitId = "e1";
        e.width = 1.0;
        e.cells = new ArrayList<int[]>();
        e.cells.add(new int[]{ex, ey});
        cfg.exits.add(e);
        cfg.simulation.maxSteps = 20;
        return com.masonfire.app.Bootstrap.create(cfg, tmp.resolve("out"), "t", tmp.resolve("logs"));
    }

    private ScenarioConfig.Facility blocker(int ix, int iy, double activationTime) {
        ScenarioConfig.Facility f = new ScenarioConfig.Facility();
        f.type = "exit-blocker";
        f.facilityId = "b1";
        f.cell = new int[]{ix, iy};
        f.enabled = true;
        f.activationTime = activationTime;
        f.capacity = 0;
        return f;
    }

    @Test
    @DisplayName("init：设施 cell 不是出口 → CFG-001")
    void initRejectsNonExitCell() throws Exception {
        try (SimContext ctx = ctx(9, 5)) {
            ScenarioConfig.Facility f = blocker(4, 4, 1.0);
            FacilitySpec spec = FacilitySpec.from(f, FacilityType.of(f.type), ctx.grid);
            ExitBlockerPlugin p = new ExitBlockerPlugin();
            PluginException ex = assertThrows(PluginException.class, () -> p.init(spec, ctx));
            assertEquals("CFG-001", ex.getErrorCode());
        }
    }

    @Test
    @DisplayName("update：到达 activationTime 关闭出口、触发事件、置 exitChangePending")
    void closesExitAtActivationTime() throws Exception {
        try (SimContext ctx = ctx(9, 5)) {
            int exitCell = ctx.grid.index(9, 5);
            assertTrue(ctx.grid.cellTypeAt(exitCell) == Grid2D.EXIT);
            ScenarioConfig.Facility f = blocker(9, 5, 1.0);
            FacilitySpec spec = FacilitySpec.from(f, FacilityType.of(f.type), ctx.grid);
            ExitBlockerPlugin p = new ExitBlockerPlugin();
            p.init(spec, ctx);
            assertFalse(p.isClosed());

            // 激活前 no-op
            p.update(new FacilityContext(ctx, AgentContext.EMPTY, 0, 0.5), 0.1);
            assertFalse(p.isClosed());
            assertFalse(p.exitChangePending());
            assertTrue(eventsOf(ctx, "facility_used").isEmpty());

            // 到达激活时刻 → 关闭
            p.update(new FacilityContext(ctx, AgentContext.EMPTY, 1, 1.0), 0.1);
            assertTrue(p.isClosed());
            assertTrue(p.exitChangePending());
            assertEquals(1, p.usedCount());
            List<Map<String, Object>> ev = eventsOf(ctx, "facility_used");
            assertEquals(1, ev.size());
            assertEquals("close", ev.get(0).get("effectType"));

            p.clearExitChange();
            assertFalse(p.exitChangePending());
            assertFalse(p.queryEffect(null).active, "关闭型设施不产生 positive 效果");
            assertEquals(1, p.availableCount());
            assertEquals(0.0, p.breachElapsedSeconds(), 1e-9);
        }
    }

    @Test
    @DisplayName("update：出口在关闭前已被外部关闭 → SIM-002（防御分支）")
    void sim002WhenExitAlreadyClosed() throws Exception {
        try (SimContext ctx = ctx(9, 5)) {
            int exitCell = ctx.grid.index(9, 5);
            ScenarioConfig.Facility f = blocker(9, 5, 0.0);
            FacilitySpec spec = FacilitySpec.from(f, FacilityType.of(f.type), ctx.grid);
            ExitBlockerPlugin p = new ExitBlockerPlugin();
            p.init(spec, ctx);
            // 外部先行关闭该出口
            assertTrue(ctx.grid.clearExitAt(exitCell));
            PluginException ex = assertThrows(PluginException.class,
                    () -> p.update(new FacilityContext(ctx, AgentContext.EMPTY, 0, 0.0), 0.1));
            assertEquals("SIM-002", ex.getErrorCode());
        }
    }

    @Test
    @DisplayName("disable：禁用后 update 不再关闭出口")
    void disablePreventsClose() throws Exception {
        try (SimContext ctx = ctx(9, 5)) {
            ScenarioConfig.Facility f = blocker(9, 5, 0.0);
            FacilitySpec spec = FacilitySpec.from(f, FacilityType.of(f.type), ctx.grid);
            ExitBlockerPlugin p = new ExitBlockerPlugin();
            p.init(spec, ctx);
            p.disable("test");
            assertFalse(p.enabled());
            p.update(new FacilityContext(ctx, AgentContext.EMPTY, 0, 0.0), 0.1);
            assertFalse(p.isClosed());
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
