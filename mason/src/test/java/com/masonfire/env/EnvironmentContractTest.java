package com.masonfire.env;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 阶段 1「三真相源收口」的契约单元测试。
 *
 * <p>核心保证：老引擎（bim-voxel）与新引擎（scenario-grid / ifc-subset）
 * 走同一份序列化实现，字段集合完全一致；BIM 元数据只由一个解析器读取；
 * 仿真尺度与 BIM 体素尺度不一致时显式告警而不是静默漂移。
 */
class EnvironmentContractTest {

    private static final ObjectMapper M = new ObjectMapper();

    private static final String SEMANTIC_JSON = "{\"floors\":1,"
            + "\"floor_slabs\":[17,32,46,59],"
            + "\"voxel_size\":0.25,"
            + "\"origin_offset\":[-10.267,-9.606,-0.7],"
            + "\"grid_dims\":[156,73,68]}";

    private static Path bimDir(Path dir) throws Exception {
        Files.write(dir.resolve("semantic_info.json"), SEMANTIC_JSON.getBytes(StandardCharsets.UTF_8));
        Files.write(dir.resolve("building.glb"), new byte[]{0});
        return dir;
    }

    @Test
    @DisplayName("semantic_info.json 只有一个解析入口，且缺失时降级不抛异常")
    void bimMetadataIsTheOnlyReader(@TempDir Path dir) throws Exception {
        Path json = dir.resolve("semantic_info.json");
        Files.write(json, SEMANTIC_JSON.getBytes(StandardCharsets.UTF_8));

        BimMetadata m = BimMetadata.read(json);
        assertTrue(m.available);
        assertEquals(1, m.floors);
        assertEquals(0.25, m.voxelSize, 1e-9);
        assertEquals(-10.267, m.originOffset[0], 1e-9);
        assertEquals(-0.7, m.originOffset[2], 1e-9);
        assertArrayEquals(new int[]{156, 73, 68}, m.gridDims);
        assertEquals(4, m.floorSlabs.size());

        assertFalse(BimMetadata.read(dir.resolve("missing.json")).available,
                "缺文件时返回空元数据，服务仍可运行");
    }

    @Test
    @DisplayName("双引擎 /environment 字段集合完全一致，只有值不同")
    void bothEnginesShareOneSchema(@TempDir Path dir) throws Exception {
        Path base = bimDir(dir);

        EnvironmentSpec legacy = EnvironmentSpec.create("bim-voxel", base);
        legacy.nx = 156;
        legacy.ny = 73;
        legacy.nz = 68;
        legacy.cellSizeM = 0.25;
        legacy.storeys.add(17);
        legacy.inputHash = "legacy-hash";
        legacy.checkScale();

        EnvironmentSpec modern = EnvironmentSpec.create("scenario-grid", base);
        modern.nx = 80;
        modern.ny = 37;
        modern.nz = 1;
        modern.cellSizeM = 0.5;
        modern.storeys.add(0);
        modern.inputHash = "modern-hash";
        modern.geometryAvailable = true;
        modern.geometrySchema = "ifc-subset-v1";
        modern.solidCount = 12;
        modern.checkScale();

        JsonNode a = EnvironmentContract.toJson(M, legacy);
        JsonNode b = EnvironmentContract.toJson(M, modern);
        assertEquals(fieldNames(a, "", new HashSet<String>()),
                fieldNames(b, "", new HashSet<String>()),
                "两个引擎必须输出同构的 environment-v1");
        assertEquals(EnvironmentSpec.SCHEMA, a.path("schema").asText());
        assertEquals("bim-voxel", a.path("source").asText());
        assertEquals("scenario-grid", b.path("source").asText());
        assertTrue(a.path("render").path("modelAvailable").asBoolean());
        assertEquals(0.25, a.path("render").path("modelVoxelSize").asDouble(), 1e-9);
        assertEquals(-10.267, a.path("world").path("originOffset").get(0).asDouble(), 1e-9,
                "真 glb 必须配真 originOffset，不能是全 0 桩");
        assertEquals(EnvironmentSpec.AXIS, a.path("world").path("axis").asText());
        // 阶段 1 补齐：统一尺度换算、拓扑、几何与构件标识都进同一份契约
        assertTrue(fieldNames(a, "", new HashSet<String>()).contains("world.scale.policy"));
        assertTrue(a.path("grid").has("obstacles") && a.path("grid").has("passabilityHash"));
        assertTrue(a.path("geometry").has("solids"));
        assertTrue(a.path("component").has("id"));
        assertEquals(EnvironmentSpec.SCALE_POLICY, a.path("world").path("scale").path("policy").asText());
        assertEquals(1.0, a.path("world").path("scale").path("voxelsPerSimCell").asDouble(), 1e-9,
                "旧引擎 0.25 网格与 0.25 体素同尺度，换算系数应为 1");
        assertEquals(2.0, b.path("world").path("scale").path("voxelsPerSimCell").asDouble(), 1e-9,
                "新引擎 0.5 cell + 0.25 体素：1 cell = 2 体素");
    }

    @Test
    @DisplayName("仿真尺度与 BIM 体素尺度不一致时显式告警")
    void scaleMismatchIsExplicit(@TempDir Path dir) throws Exception {
        Path base = bimDir(dir);
        EnvironmentSpec s = EnvironmentSpec.create("scenario-grid", base);
        s.cellSizeM = 0.5;
        s.checkScale();
        assertTrue(s.warnings.toString().contains("cellSizeM"),
                "0.5 与 0.25 不同必须写进 warnings，不能让前端猜");

        EnvironmentSpec same = EnvironmentSpec.create("bim-voxel", base);
        same.cellSizeM = 0.25;
        same.checkScale();
        assertFalse(same.warnings.toString().contains("cellSizeM"),
                "尺度一致时不应产生误导性告警");
    }

    @Test
    @DisplayName("缺少 BIM 资产时契约给出降级信息，不抛异常")
    void missingBimAssetsDegrade(@TempDir Path dir) throws Exception {
        EnvironmentSpec s = EnvironmentSpec.create("bim-voxel", dir);
        assertFalse(s.modelAvailable);
        assertTrue(s.warnings.toString().contains("building.glb"));
        assertTrue(s.warnings.toString().contains("semantic_info.json"));
        JsonNode j = EnvironmentContract.toJson(M, s);
        assertEquals(3, j.path("world").path("originOffset").size());
        assertEquals("/ifc_output/building.glb", j.path("render").path("modelUrl").asText());
    }

    private static Set<String> fieldNames(JsonNode node, String prefix, Set<String> out) {
        node.fieldNames().forEachRemaining(k -> {
            String p = prefix.isEmpty() ? k : prefix + "." + k;
            out.add(p);
            JsonNode child = node.get(k);
            if (child != null && child.isObject()) {
                fieldNames(child, p, out);
            }
        });
        return out;
    }
}
