package com.masonfire.config;

import com.masonfire.bim.GeometryImporter;
import com.masonfire.bim.IfcFixtures;
import com.masonfire.core.SimContext;
import com.masonfire.grid.Grid2D;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 阶段 B / B3：ifc-subset-v1 配置分支与错误码（AC-01-01~06、SEC-001）。 */
class BimConfigTest {

    @TempDir
    Path tmp;

    private static String config(String bimPath, String storey, int gx, int gy) {
        String storeyPart = storey == null ? "" : ",\"storey\":\"" + storey + "\"";
        return "{\n"
                + "  \"scenarioId\": \"bim-test\",\n"
                + "  \"schemaVersion\": \"1.0.0\",\n"
                + "  \"building\": {\"bimFormat\": \"ifc-subset-v1\", \"origin\": [0,0,0], "
                + "\"gridMax\": [" + gx + "," + gy + "], \"bimPath\": \"" + bimPath + "\""
                + storeyPart + "},\n"
                + "  \"grid\": {\"cellSizeM\": 0.5},\n"
                + "  \"agents\": {\"count\": 0, \"seed\": 7, \"moduleId\": \"mock\", "
                + "\"moduleVersion\": \"0.1.0\", \"spawnMode\": \"random\"},\n"
                + "  \"exits\": [],\n"
                + "  \"simulation\": {\"maxSteps\": 100, \"maxTime\": 1200.0, "
                + "\"timeStep\": 0.1, \"maxExits\": 20},\n"
                + "  \"outputs\": {\"metrics\": []}\n"
                + "}";
    }

    private Path writeIfc(String content) throws Exception {
        Path p = tmp.resolve("minimal.ifc");
        Files.write(p, content.getBytes(StandardCharsets.UTF_8));
        return p;
    }

    private ScenarioConfig load(String json) throws Exception {
        return new ConfigLoader().load(json.getBytes(StandardCharsets.UTF_8), "test", tmp);
    }

    private static ConfigException expect(String code, ThrowingCall call) throws Exception {
        ConfigException e = assertThrows(ConfigException.class, call::run);
        assertEquals(code, e.code());
        return e;
    }

    private interface ThrowingCall {
        void run() throws Exception;
    }

    @Test
    @DisplayName("AC-01-01/04 BIM 场景加载：几何/网格/出口由文件推导，inputHash = 文件 SHA-256")
    void bimConfigLoadsAndHashesFileContent() throws Exception {
        Path ifc = writeIfc(IfcFixtures.spf());
        ScenarioConfig cfg = load(config("minimal.ifc", "1F", 120, 120));

        assertNotNull(cfg.geometry);
        assertNotNull(cfg.bimPlan);
        assertEquals(24, cfg.grid.nx.intValue());
        assertEquals(20, cfg.grid.ny.intValue());
        assertFalse(cfg.exits.isEmpty(), "出口候选应由几何导出");
        assertEquals("1F", cfg.bimPlan.storeyName);
        assertEquals(GeometryImporter.sha256(Files.readAllBytes(ifc)), cfg.inputHash);
        assertEquals(64, cfg.inputHash.length());

        ScenarioConfig again = load(config("minimal.ifc", "1F", 120, 120));
        assertEquals(cfg.inputHash, again.inputHash, "AC-01-04 重复导入哈希一致");
        assertEquals(cfg.configHash, again.configHash);
    }

    @Test
    @DisplayName("AC-01-05 BIM 尺寸超 gridMax → BIM-003；AC-01-06 gridMax 超硬上限 → CFG-008")
    void gridLimits() throws Exception {
        writeIfc(IfcFixtures.spf());
        expect("BIM-003", () -> load(config("minimal.ifc", "1F", 10, 10)));
        expect("CFG-008", () -> load(config("minimal.ifc", "1F", 501, 500)));
    }

    @Test
    @DisplayName("CFG-001 缺 bimPath / 未知楼层；SEC-001 路径穿越")
    void configAndSecurityErrors() throws Exception {
        writeIfc(IfcFixtures.spf());
        String noPath = config("minimal.ifc", null, 120, 120)
                .replace(", \"bimPath\": \"minimal.ifc\"", "");
        expect("CFG-001", () -> load(noPath));
        expect("CFG-001", () -> load(config("minimal.ifc", "9F", 120, 120)));
        expect("SEC-001", () -> load(config("../evil.ifc", null, 120, 120)));
        expect("SEC-001", () -> load(config("C:/evil.ifc", null, 120, 120)));
    }

    @Test
    @DisplayName("AC-01-02/03 损坏 SPF → BIM-001；单位缺失 → BIM-002")
    void importErrorsSurfaceOriginalCodes() throws Exception {
        writeIfc("this is not a STEP file");
        expect("BIM-001", () -> load(config("minimal.ifc", null, 120, 120)));

        String noUnit = IfcFixtures.replace(
                "#1= IFCPROJECT('g',$,'proj',$,$,$,$,(#2),#10);",
                "#1= IFCPROJECT('g',$,'proj',$,$,$,$,(#2),$);",
                "#10= IFCUNITASSIGNMENT((#11));\n", "",
                "#11= IFCSIUNIT(*,.LENGTHUNIT.,.MILLI.,.METRE.);\n", "");
        writeIfc(noUnit);
        expect("BIM-002", () -> load(config("minimal.ifc", null, 120, 120)));
    }

    @Test
    @DisplayName("CFG-002 BIM 文件不存在；日志脱敏只留末级目录 + 文件名")
    void missingBimFile() throws Exception {
        ConfigException e = expect("CFG-002",
                () -> load(config("does-not-exist.ifc", null, 120, 120)));
        assertFalse(e.getMessage().contains(tmp.toString()), "日志不得暴露绝对路径");
    }

    @Test
    @DisplayName("SimContext BIM 分支：使用推导网格、几何只作可视化、燃料对齐")
    void simContextUsesBimPlan() throws Exception {
        writeIfc(IfcFixtures.spf());
        ScenarioConfig cfg = load(config("minimal.ifc", "1F", 120, 120));
        try (SimContext ctx = com.masonfire.app.Bootstrap.create(cfg, tmp.resolve("out"), "t", tmp.resolve("logs"))) {
            assertEquals(cfg.bimPlan.grid, ctx.grid);
            assertEquals(cfg.grid.nx.intValue(), ctx.grid.nx());
            assertEquals(cfg.grid.ny.intValue(), ctx.grid.ny());
            assertNotNull(ctx.geometry);
            assertTrue(((com.masonfire.bim.BuildingGeometry) ctx.geometry).has3D());
            // 仿真状态严格 2D：cellType 数组长度恰为 nx*ny，无 z 维
            assertEquals(ctx.grid.nx() * ctx.grid.ny(), ctx.grid.size());
            assertEquals("grid2d", ctx.manifest.spatialModel);

            int combustible = 0;
            for (int i = 0; i < ctx.grid.size(); i++) {
                float fuel = ctx.fire.fuelLoadAt(i);
                if (ctx.grid.isStaticallyPassable(i)) {
                    assertEquals(1.0f, fuel, 1e-6f, "可通行 cell 应有燃料: " + i);
                    combustible++;
                } else {
                    assertEquals(0.0f, fuel, 1e-6f, "障碍 cell 应无燃料: " + i);
                }
            }
            assertTrue(combustible > 0);
            assertEquals(null, ctx.grid.firstInvalidExit());
        }
    }

    @Test
    @DisplayName("显式配置出口优先于几何导出；内联 json-geometry-v1 路径不受影响")
    void explicitExitsAndInlinePathUnchanged() throws Exception {
        writeIfc(IfcFixtures.spf());
        String withExplicit = config("minimal.ifc", null, 120, 120)
                .replace("\"exits\": []", "\"exits\": [{\"exitId\":\"manual\",\"width\":1.2,\"cells\":[[1,1]]}]");
        ScenarioConfig bim = load(withExplicit);
        assertTrue(bim.exits.stream().anyMatch(e -> "manual".equals(e.exitId)));
        assertTrue(bim.exits.stream().anyMatch(e -> e.exitId.startsWith("bim-exit-")));

        ScenarioConfig inline = new ConfigLoader().load(
                com.masonfire.TestFixtures.minimalJson().getBytes(StandardCharsets.UTF_8), "inline");
        assertEquals(null, inline.bimPlan);
        assertEquals(null, inline.geometry);
        assertEquals(10, inline.grid.nx.intValue());
        assertEquals(64, inline.inputHash.length());
        assertFalse(inline.inputHash.equals(bim.inputHash));
    }
}
