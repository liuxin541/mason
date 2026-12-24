package com.masonfire.agent;

import com.masonfire.field.FlowFieldSet;

import com.masonfire.TestFixtures;
import com.masonfire.config.ScenarioConfig;
import com.masonfire.core.SimContext;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Map;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * FR-15 救援队：进入（AC-15-01/06）、搜索 tie-break（AC-15-04）、引导指定出口（AC-15-05）、
 * 到达时间（AC-15-03）、不计入疏散统计（AC-15-07）。
 */
class RescueDirectorTest {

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
        cfg.simulation.maxSteps = 40;
        cfg.behavior.smokeBlockThreshold = 2000.0;
        if (tweak != null) {
            tweak.accept(cfg);
        }
        return com.masonfire.app.Bootstrap.create(cfg, tmp.resolve("out"), "r", tmp.resolve("logs"));
    }

    private static ScenarioConfig.Rescue rescue(int maxTeams, int ex, int ey, int radius) {
        ScenarioConfig.Rescue r = new ScenarioConfig.Rescue();
        r.maxTeams = maxTeams;
        r.startTime = 0.0;
        r.entryCell = new int[]{ex, ey};
        r.searchRadius = radius;
        r.searchIntervalSteps = 1;
        r.guideDurationSteps = 10;
        r.spawnTimeoutSteps = 3;
        return r;
    }

    private static AgentRecords civilians(int nx, int ny, int[][] cells) {
        AgentRecords rec = new AgentRecords(cells.length, nx * ny);
        for (int i = 0; i < cells.length; i++) {
            rec.cellIndex[i] = cells[i][1] * nx + cells[i][0];
        }
        return rec;
    }

    @Test
    @DisplayName("AC-15-01/05: 救援队进入并给半径内 Agent 指定出口")
    void spawnsAndAssignsGuideExit() throws Exception {
        int nx = 20;
        int ny = 10;
        try (SimContext ctx = ctx(nx, ny, c -> {
            c.rescue = rescue(1, 1, 5, 6);
            c.rescue.searchIntervalSteps = 60; // 第 1 步只进入不搜索，便于断言进入位置
        })) {
            AgentRecords rec = civilians(nx, ny, new int[][]{{6, 5}, {7, 5}});
            RescueDirector d = new RescueDirector(ctx.grid, ctx.config.rescue, rec);
            FlowFieldSet fields = new FlowFieldSet(ctx.grid, ctx.config, ctx.smoke.field(), 0);

            d.step(ctx, 1, 0.1, fields);
            assertTrue(d.isSpawned(0), "startTime 到时且 entryCell 可用 → 生成救援队");
            assertEquals(ctx.grid.index(1, 5), d.cellOf(0));

            // 第 60 步触发搜索 → 半径内 Agent 获得指定出口
            d.step(ctx, 60, 6.0, fields);
            for (int i = 0; i < rec.count; i++) {
                int g = d.guideExitFor(i);
                assertTrue(g >= 0, "半径内 Agent 应获得指定出口");
                assertEquals(60 + 10, d.guideUntilStepFor(i), "引导持续 guideDurationSteps 步");
            }
        }
    }

    @Test
    @DisplayName("AC-15-04: 同人数目标按 cell (ix,iy) 字典序 tie-break，且可复现")
    void searchTieBreakByCellLexicographic() throws Exception {
        int nx = 20;
        int ny = 10;
        try (SimContext ctx = ctx(nx, ny, c -> c.rescue = rescue(1, 1, 5, 10))) {
            // 两个目标各 1 人：(8,5) 与 (4,5) → 应选 ix 更小的 (4,5)
            AgentRecords rec = civilians(nx, ny, new int[][]{{8, 5}, {4, 5}});
            RescueDirector d = new RescueDirector(ctx.grid, ctx.config.rescue, rec);
            FlowFieldSet fields = new FlowFieldSet(ctx.grid, ctx.config, ctx.smoke.field(), 0);

            d.step(ctx, 1, 0.1, fields);
            int first = d.guideExitFor(1); // (4,5) 的 Agent
            assertTrue(first >= 0);

            // 重跑同样输入，结果必须一致（确定性）
            RescueDirector d2 = new RescueDirector(ctx.grid, ctx.config.rescue, rec);
            d2.step(ctx, 1, 0.1, fields);
            assertEquals(first, d2.guideExitFor(1));
        }
    }

    @Test
    @DisplayName("AC-15-03: 救援队到达目标区，记录到达时间与 rescue_arrived 事件")
    void arrivalRecorded() throws Exception {
        int nx = 20;
        int ny = 10;
        try (SimContext ctx = ctx(nx, ny, c -> c.rescue = rescue(1, 1, 5, 5))) {
            AgentRecords rec = civilians(nx, ny, new int[][]{{2, 5}});
            RescueDirector d = new RescueDirector(ctx.grid, ctx.config.rescue, rec);
            FlowFieldSet fields = new FlowFieldSet(ctx.grid, ctx.config, ctx.smoke.field(), 0);

            for (int step = 1; step <= 5; step++) {
                d.step(ctx, step, step * 0.1, fields);
            }
            assertTrue(d.hasArrived(0), "相邻目标应在数步内到达");
            assertTrue(d.firstArrivalTime() > 0, "到达时间必须记录");

            int arrived = 0;
            for (Map<String, Object> row : ctx.runWriter.events()) {
                if ("rescue_arrived".equals(row.get("eventType"))) {
                    arrived++;
                    assertEquals(RescueDirector.agentId(0), row.get("agentId"));
                }
            }
            assertEquals(1, arrived);
        }
    }

    @Test
    @DisplayName("AC-15-06: entryCell 持续不可通行超时 → rescue_spawn_failed，仿真不中断")
    void spawnFailureEmitsEvent() throws Exception {
        int nx = 20;
        int ny = 10;
        try (SimContext ctx = ctx(nx, ny, c -> c.rescue = rescue(1, nx - 1, ny - 1, 5))) {
            // 右下角是墙且其后无更多 cell → 顺延也找不到可通行 cell
            AgentRecords rec = civilians(nx, ny, new int[][]{{2, 5}});
            RescueDirector d = new RescueDirector(ctx.grid, ctx.config.rescue, rec);
            FlowFieldSet fields = new FlowFieldSet(ctx.grid, ctx.config, ctx.smoke.field(), 0);

            for (int step = 1; step <= 6; step++) {
                d.step(ctx, step, step * 0.1, fields);
            }
            assertFalse(d.isSpawned(0));
            assertTrue(d.spawnFailed());
            int failed = 0;
            for (Map<String, Object> row : ctx.runWriter.events()) {
                if ("rescue_spawn_failed".equals(row.get("eventType"))) {
                    failed++;
                }
            }
            assertEquals(1, failed, "超时只记一次 rescue_spawn_failed");
        }
    }

    @Test
    @DisplayName("AC-15-07: 救援队不计入 agents.count 疏散统计")
    void rescueTeamsAreNotCivilians() throws Exception {
        int nx = 12;
        int ny = 10;
        ScenarioConfig cfg = TestFixtures.config(nx, ny, 0.0, "simplified-v1");
        ScenarioConfig.Exit e = new ScenarioConfig.Exit();
        e.exitId = "e1";
        e.width = 1.0;
        e.cells = new ArrayList<int[]>();
        e.cells.add(new int[]{nx - 1, ny / 2});
        cfg.exits.add(e);
        cfg.agents.count = 2;
        cfg.agents.moduleId = "default";
        cfg.agents.moduleVersion = null;
        cfg.agents.spawnMode = "explicit";
        cfg.agents.spawnCells = new ArrayList<int[]>();
        cfg.agents.spawnCells.add(new int[]{5, 5});
        cfg.agents.spawnCells.add(new int[]{6, 5});
        cfg.rescue = rescue(1, 1, 5, 6);
        cfg.simulation.maxSteps = 8;

        try (SimContext ctx = com.masonfire.app.Bootstrap.create(cfg, tmp.resolve("out"), "rv", tmp.resolve("logs"))) {
            com.masonfire.output.RunManifest m = new com.masonfire.core.SimEngine(ctx).run();
            assertEquals(2, ctx.config.agents.count, "agents.count 不得包含救援队");
            assertNotNull(m.agentModuleVersion);

            // 契约以落盘 trajectory 为准：救援队出现为 rescue-0000，普通 Agent 仍为 agent-0000
            com.fasterxml.jackson.databind.JsonNode out =
                    new com.fasterxml.jackson.databind.ObjectMapper()
                            .readTree(ctx.runDir.resolve("output.json").toFile());
            java.util.Set<String> rescueIds = new java.util.HashSet<String>();
            java.util.Set<String> civIds = new java.util.HashSet<String>();
            for (com.fasterxml.jackson.databind.JsonNode row : out.path("trajectory")) {
                String id = row.path("agentId").asText();
                if (id.startsWith("rescue-")) {
                    rescueIds.add(id);
                } else {
                    civIds.add(id);
                }
            }
            assertFalse(rescueIds.isEmpty(), "救援队须出现在轨迹中");
            assertEquals(2, civIds.size(), "普通 Agent 集合应等于 agents.count");
            // 事件里不得把救援队计入疏散
            for (Map<String, Object> row : ctx.runWriter.events()) {
                assertFalse(String.valueOf(row.get("agentId")).startsWith("rescue-")
                        && "agent_evacuated".equals(row.get("eventType")));
            }
        }
    }
}
