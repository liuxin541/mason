package com.masonfire.env;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.masonfire.config.ConfigException;
import com.masonfire.config.ScenarioConfig;
import com.masonfire.grid.Grid2D;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 阶段 2：三个环境构件与注册表的单元测试。 */
class EnvironmentProviderTest {

    private static final ObjectMapper M = new ObjectMapper();
    private static final int NX = 20;
    private static final int NY = 12;
    private static final int DEPTH = 8;

    @TempDir Path dir;

    private EnvironmentInput input;

    @BeforeEach
    void setUp() throws Exception {
        Files.write(dir.resolve("semantic_info.json"),
                ("{\"floors\":1,\"floor_slabs\":[2],\"voxel_size\":0.25,"
                        + "\"origin_offset\":[-10.267,-9.606,-0.7],"
                        + "\"grid_dims\":[" + NX + "," + NY + "," + DEPTH + "]}")
                        .getBytes(StandardCharsets.UTF_8));
        Files.write(dir.resolve("building.glb"), new byte[]{1, 2, 3});

        byte[] cells = new byte[NX * NY * DEPTH];
        int ground = 4;   // floor_slabs[0] + 2
        for (int x = 0; x < NX; x++) {
            for (int y = 0; y < NY; y++) {
                boolean border = x == 0 || y == 0 || x == NX - 1 || y == NY - 1;
                cells[(ground * NY + y) * NX + x] = (byte) (border
                        ? VoxelVolume.TYPE_WALL : VoxelVolume.TYPE_EMPTY);
            }
        }
        cells[(ground * NY + 1) * NX + 1] = VoxelVolume.TYPE_EXIT;
        VoxelVolume.write(dir.resolve("voxel_grid.voxel"), NX, NY, DEPTH, 0.25, cells);

        ScenarioConfig cfg = new ScenarioConfig();
        cfg.building = new ScenarioConfig.Building();
        cfg.grid = new ScenarioConfig.Grid();
        cfg.grid.nx = NX;
        cfg.grid.ny = NY;
        cfg.grid.cellSizeM = 0.5;
        cfg.normalize();
        Grid2D grid = Grid2D.rectangle(NX, NY);
        grid.markExitCells("E1", Arrays.asList(new int[]{0, 1}));
        input = new EnvironmentInput(cfg, grid, null, dir);
    }

    @Test
    @DisplayName("注册表自动列出三个环境构件，未知 id 返回 MOD-001")
    void registryExposesThreeProviders() {
        List<String> ids = EnvironmentRegistry.ids();
        assertEquals(3, ids.size());
        assertTrue(ids.contains(IfcSubsetEnvironmentProvider.ID));
        assertTrue(ids.contains(VoxelEnvironmentProvider.ID));
        assertTrue(ids.contains(ProceduralEnvironmentProvider.ID));
        assertEquals("1.0", EnvironmentRegistry.versionOf(ProceduralEnvironmentProvider.ID));
        assertTrue(EnvironmentRegistry.descriptionOf(ProceduralEnvironmentProvider.ID).contains("Java"));

        ConfigException e = assertThrows(ConfigException.class,
                () -> EnvironmentRegistry.describe("no-such-env", input));
        assertEquals("MOD-001", e.code());
    }

    @Test
    @DisplayName("三个构件输出同构契约：obstacles / solids / scale / passabilityHash 一个不少")
    void allProvidersEmitSameContractShape() throws Exception {
        Set<String> shape = null;
        for (String id : EnvironmentRegistry.ids()) {
            EnvironmentSpec s = EnvironmentRegistry.describe(id, input);
            s.componentId = id;
            JsonNode j = EnvironmentContract.toJson(M, s);
            Set<String> names = fieldNames(j, "", new HashSet<String>());
            if (shape == null) shape = names;
            assertEquals(shape, names, id + " 必须与其它环境构件同构");

            assertEquals(NX, s.nx);
            assertEquals(NY, s.ny);
            assertEquals(NX * NY, s.passableCount + s.obstacleCount,
                    id + " 可通行 + 障碍必须铺满整张仿真网格");
            assertEquals(64, s.passabilityHash.length(), id + " 必须给出可比对的可通行集合指纹");
            assertTrue(s.passableCount > 0);
            assertFalse(s.solids.isEmpty(), id + " 必须提供可渲染的 solids");
            assertEquals(EnvironmentSpec.SCALE_POLICY,
                    j.path("world").path("scale").path("policy").asText());
            assertTrue(j.path("grid").has("obstacles"));
            assertTrue(j.path("geometry").has("solids"));
            assertEquals(id, j.path("component").path("id").asText());
        }
    }

    @Test
    @DisplayName("0.25 / 0.5 口径由 world.scale 唯一给出，前端不再猜")
    void scaleIsFixedByContract() throws Exception {
        EnvironmentSpec s = EnvironmentRegistry.describe(
                ProceduralEnvironmentProvider.ID, input);
        JsonNode j = EnvironmentContract.toJson(M, s);
        assertEquals(0.5, j.path("grid").path("cellSizeM").asDouble(), 1e-9);
        assertEquals(0.25, j.path("render").path("modelVoxelSize").asDouble(), 1e-9);
        assertEquals(2.0, s.voxelPerSimCell(), 1e-9);
        assertEquals(0.5, s.simCellsPerVoxel(), 1e-9);
        assertEquals(2.0, j.path("world").path("scale").path("voxelsPerSimCell").asDouble(), 1e-9);
        assertEquals(0.5, j.path("world").path("scale").path("simCellsPerVoxel").asDouble(), 1e-9);
        assertTrue(s.warnings.toString().contains("cellSizeM"),
                "尺度不一致必须显式告警，而不是静默混用");
    }

    @Test
    @DisplayName("Java 程序化环境可复现：同一输入输出相同指纹与相同 solids")
    void proceduralIsReproducible() throws Exception {
        EnvironmentSpec a = EnvironmentRegistry.describe(
                ProceduralEnvironmentProvider.ID, input);
        EnvironmentSpec b = EnvironmentRegistry.describe(
                ProceduralEnvironmentProvider.ID, input);
        assertEquals(a.passabilityHash, b.passabilityHash);
        assertEquals(a.inputHash, b.inputHash);
        assertEquals(a.solidCount, b.solidCount);
        assertEquals(a.obstacleCount, b.obstacleCount);
        assertTrue(a.inputHash.startsWith("procedural:"));

        List<String> kinds = new ArrayList<String>();
        for (EnvSolid so : a.solids) kinds.add(so.kind);
        assertTrue(kinds.contains("wall"));
        assertTrue(kinds.contains("slab"));
        assertTrue(kinds.contains("exit"));
    }

    @Test
    @DisplayName("体素构件按 scale 归一化到仿真网格，不把 0.25 分辨率直接当契约尺寸")
    void voxelProviderProjectedToSimGrid() throws Exception {
        EnvironmentSpec s = EnvironmentRegistry.describe(
                VoxelEnvironmentProvider.ID, input);
        assertEquals("bim-voxel", s.source);
        assertEquals(NX, s.nx);
        assertEquals(NY, s.ny);
        assertTrue(s.passableCount > 0);
        assertFalse(s.solids.isEmpty());
        assertEquals("bim-voxel-v1", s.geometrySchema);
    }

    @Test
    @DisplayName("构件构造失败统一包装为 ENV-001，供 /reconfigure 事务回滚")
    void brokenProviderIsWrapped() {
        EnvironmentRegistry.register("test-broken-env", "0.0", "故意抛错", null,
                () -> new BrokenProvider());
        try {
            ConfigException e = assertThrows(ConfigException.class,
                    () -> EnvironmentRegistry.describe("test-broken-env", input));
            assertEquals("ENV-001", e.code());
        } finally {
            EnvironmentRegistry.unregister("test-broken-env");
        }
    }

    private static final class BrokenProvider implements EnvironmentProvider {
        @Override public String id() { return "test-broken-env"; }
        @Override public String version() { return "0.0"; }
        @Override public EnvironmentSpec describe(EnvironmentInput in) {
            throw new IllegalStateException("boom");
        }
        @Override public int[] passableCells(EnvironmentInput in) { return new int[0]; }
    }

    private static Set<String> fieldNames(JsonNode node, String prefix, Set<String> out) {
        node.fieldNames().forEachRemaining(k -> {
            String p = prefix.isEmpty() ? k : prefix + "." + k;
            out.add(p);
            JsonNode child = node.get(k);
            if (child != null && child.isObject()) fieldNames(child, p, out);
        });
        return out;
    }
}
