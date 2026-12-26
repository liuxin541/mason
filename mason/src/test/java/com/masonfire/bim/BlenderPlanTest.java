package com.masonfire.bim;

import com.masonfire.TestFixtures;
import com.masonfire.app.Bootstrap;
import com.masonfire.config.ConfigLoader;
import com.masonfire.config.ScenarioConfig;
import com.masonfire.core.SimContext;
import com.masonfire.core.SimEngine;
import com.masonfire.grid.Grid2D;
import com.masonfire.output.RunManifest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * V3-8：Blender 教学楼 GLB → 仿真平面（blender-plan-v1）→ Grid2D / 出口 / 人员一体化。
 *
 * <p>护栏点：几何 sidecar 不新增冻结 Schema 字段（复用 building.bimPath）；墙体来自 GLB；
 * 四个模型出口可通行；28 名人员出生格全部合法；场景能在预算内跑到终态。
 */
class BlenderPlanTest {

    private static final String SCENARIO = "teaching-building.json";

    @TempDir
    Path tmp;

    @Test
    @DisplayName("V3-8: 教学楼模型驱动平面 → Grid2D 51×31，4 个出口，28 人可完整疏散")
    void teachingBuildingPlanDrivesSimulation() throws Exception {
        ScenarioConfig cfg = new ConfigLoader().load(TestFixtures.scenarioDir("bim", SCENARIO));
        assertNotNull(cfg.geometryPlan, "bimPath 应被解析为 blender-plan-v1 几何 sidecar");
        assertEquals("teaching_building.glb", cfg.geometryPlan.sourceModel);
        assertEquals("/models/teaching_building.glb", cfg.geometryPlan.modelUrl);
        assertEquals(51, cfg.geometryPlan.nx);
        assertEquals(31, cfg.geometryPlan.ny);
        assertEquals(4, cfg.geometryPlan.exits.size());
        assertEquals(28, cfg.agents.count);
        assertEquals(28, cfg.agents.spawnCells.size());

        RunManifest m;
        int evacuated = 0;
        int incap = 0;
        int terminal = 0;
        try (SimContext ctx = Bootstrap.create(cfg, tmp.resolve("out"), "teaching")) {
            Grid2D grid = ctx.grid;
            assertEquals(51, grid.nx());
            assertEquals(31, grid.ny());
            // 墙体确实来自模型（不是矩形空场）：大量不可通行格 + 内墙
            int walls = 0;
            for (int i = 0; i < grid.size(); i++) {
                if (!grid.isStaticallyPassable(i)) {
                    walls++;
                }
            }
            assertTrue(walls > 450, "模型墙体+家具应栅格化进网格，实际不可通行=" + walls);
            assertEquals(4, grid.exitIds().size(), "模型四个 Exit_Door_* 应成为 4 个出口");
            assertEquals(null, grid.firstInvalidExit(), "每个出口都必须紧邻可通行格");

            SimEngine engine = new SimEngine(ctx);
            engine.init();
            assertEquals(4, ctx.exitCountInitial);

            while (!ctx.terminated && ctx.step < cfg.simulation.maxSteps) {
                engine.step();
            }
            evacuated = countState(ctx, "evacuated");
            incap = countState(ctx, "incapacitated");
            terminal = evacuated + incap;
            ctx.terminated = true;
            m = engine.finalizeRun();
        }
        assertEquals("all_terminal", m.terminationReason,
                "教学楼模型驱动场景应在预算内到达 all_terminal: finalStep=" + m.finalStep);
        assertTrue(evacuated > 0, "应有人经模型出口撤离，实际 evacuated=" + evacuated);
        assertEquals(28, terminal, "全部 28 人应进入终态：撤离 " + evacuated + " + 失能 " + incap);
    }

    @Test
    @DisplayName("V3-9: 教学楼上层场景（F2）由 GLB 生成，2 个楼梯口出口 + 28 人可完整疏散")
    void upperFloorUsesStairwellExits() throws Exception {
        ScenarioConfig cfg = new ConfigLoader().load(TestFixtures.scenarioDir("bim", "teaching-building-l2.json"));
        assertNotNull(cfg.geometryPlan);
        assertEquals("L2", cfg.geometryPlan.storey);
        assertEquals(2, cfg.geometryPlan.exits.size());
        assertTrue(cfg.geometryPlan.exits.stream().allMatch(e -> e.label != null && e.label.contains("楼梯")),
                "上层出口应为楼梯口");
        assertEquals(28, cfg.agents.spawnCells.size());

        RunManifest m;
        int evacuated = 0;
        int terminal = 0;
        try (SimContext ctx = Bootstrap.create(cfg, tmp.resolve("out-l2"), "teaching-l2")) {
            Grid2D grid = ctx.grid;
            int walls = 0;
            for (int i = 0; i < grid.size(); i++) {
                if (!grid.isStaticallyPassable(i)) {
                    walls++;
                }
            }
            assertTrue(walls > 550, "F2 模型墙体+家具应栅格化进网格，实际不可通行=" + walls);
            assertEquals(2, grid.exitIds().size(), "F2 应有 2 个楼梯口出口");
            assertEquals(null, grid.firstInvalidExit(), "每个楼梯口出口都必须紧邻可通行格");
            SimEngine engine = new SimEngine(ctx);
            engine.init();
            assertEquals(2, ctx.exitCountInitial);
            while (!ctx.terminated && ctx.step < cfg.simulation.maxSteps) {
                engine.step();
            }
            evacuated = countState(ctx, "evacuated");
            terminal = evacuated + countState(ctx, "incapacitated");
            ctx.terminated = true;
            m = engine.finalizeRun();
        }
        assertEquals("all_terminal", m.terminationReason,
                "F2 场景应在预算内到达 all_terminal: finalStep=" + m.finalStep);
        assertTrue(evacuated > 0, "应有人经楼梯口撤离，实际 evacuated=" + evacuated);
        assertEquals(28, terminal, "全部 28 人应进入终态");
    }

    @Test
    @DisplayName("V3-12: 折展全楼场景（4 层 112 人同场）经楼梯井下行、共用首层 4 出口可完整疏散")
    void foldedWholeBuildingRunsAll112() throws Exception {
        ScenarioConfig cfg = new ConfigLoader().load(TestFixtures.scenarioDir("bim", "teaching-building-all.json"));
        assertNotNull(cfg.geometryPlan);
        assertEquals(59, cfg.geometryPlan.nx);
        assertEquals(124, cfg.geometryPlan.ny);
        assertEquals(4, cfg.geometryPlan.exits.size());
        assertEquals(112, cfg.agents.count);
        assertEquals(112, cfg.agents.spawnCells.size());
        RunManifest m;
        int evacuated = 0;
        int terminal = 0;
        int walls = 0;
        try (SimContext ctx = Bootstrap.create(cfg, tmp.resolve("out-all"), "teaching-all")) {
            Grid2D grid = ctx.grid;
            assertEquals(59, grid.nx());
            assertEquals(124, grid.ny());
            for (int i = 0; i < grid.size(); i++) {
                if (!grid.isStaticallyPassable(i)) walls++;
            }
            assertTrue(walls > 2000, "折展网格墙体应 >2000，实际=" + walls);
            assertEquals(4, grid.exitIds().size());
            assertEquals(null, grid.firstInvalidExit());
            SimEngine engine = new SimEngine(ctx);
            engine.init();
            while (!ctx.terminated && ctx.step < cfg.simulation.maxSteps) {
                engine.step();
            }
            evacuated = countState(ctx, "evacuated");
            terminal = evacuated + countState(ctx, "incapacitated");
            ctx.terminated = true;
            m = engine.finalizeRun();
        }
        assertEquals("all_terminal", m.terminationReason,
                "全楼折展场景应到达 all_terminal: finalStep=" + m.finalStep);
        assertEquals(112, terminal, "全部 112 人应进入终态：撤离 " + evacuated);
        assertTrue(evacuated > 28, "应有上层人员经楼梯井下到首层并撤离（>28），实际=" + evacuated);
    }

    @Test
    @DisplayName("V3-8: 模型平面 sidecar 网格尺寸不一致必须 CFG-001 拒绝（防止模型与网格错配静默通过）")
    void mismatchedGeometryIsRejected() throws Exception {
        String bad = "{\n"
                + "  \"scenarioId\": \"bad-blender\",\n"
                + "  \"schemaVersion\": \"1.0.0\",\n"
                + "  \"building\": {\"bimFormat\": \"json-geometry-v1\", \"origin\": [0,0,0], \"bimPath\": \"bad.geometry.json\"},\n"
                + "  \"grid\": {\"nx\": 10, \"ny\": 10, \"cellSizeM\": 0.5},\n"
                + "  \"agents\": {\"count\": 0, \"seed\": 1, \"moduleId\": \"default\", \"spawnMode\": \"random\"},\n"
                + "  \"exits\": []\n"
                + "}\n";
        Path geo = tmp.resolve("bad.geometry.json");
        java.nio.file.Files.write(geo, ("{\"schema\":\"blender-plan-v1\",\"nx\":51,\"ny\":31,"
                + "\"cellSizeM\":0.5,\"modelUrl\":\"/models/teaching_building.glb\","
                + "\"obstacles\":[\"0\"]}")
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Path scrub = tmp.resolve("bad.scenario.json");
        java.nio.file.Files.write(scrub, bad.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        org.junit.jupiter.api.Assertions.assertThrows(
                com.masonfire.config.ConfigException.class,
                () -> new ConfigLoader().load(scrub));
    }

    private static int countState(SimContext ctx, String state) {
        int n = 0;
        for (com.masonfire.spi.AgentOutput.AgentFrame f : ctx.agentModule.collectOutput().frames) {
            if (state.equals(f.state)) {
                n++;
            }
        }
        return n;
    }
}