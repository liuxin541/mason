package com.masonfire.env;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Python BIM 管线产物 {@code semantic_info.json} 的<b>唯一</b>解析入口（environment-v1）。
 *
 * <p>阶段 1「三真相源收口」：此前前端直接 fetch 该文件、旧引擎用正则另解析一遍
 * （{@code sim.app.fireescape.SemanticInfo}）、新引擎又硬编码了一份全 0 桩，三处口径各自漂移。
 * 现在所有需要 BIM 世界坐标 / 体素尺度的调用方都经此类读取同一份文件，
 * 并由 {@link EnvironmentSpec} 统一对外发布。
 *
 * <p>文件缺失或解析失败时返回 {@code available=false} 的空对象，不抛异常——
 * 无 BIM 资产时服务仍可运行（FR-05 降级路径）。
 */
public final class BimMetadata {

    private static final ObjectMapper M = new ObjectMapper();

    public boolean available;
    public int floors;
    public double voxelSize;
    public double[] originOffset = {0.0, 0.0, 0.0};
    public int[] gridDims = {0, 0, 0};
    public List<Integer> floorSlabs = new ArrayList<Integer>();

    private BimMetadata() {
    }

    /** 无 BIM 元数据时的空值（originOffset 全 0，调用方须记录 warning）。 */
    public static BimMetadata absent() {
        return new BimMetadata();
    }

    public static BimMetadata read(Path json) throws IOException {
        BimMetadata m = new BimMetadata();
        if (json == null || !Files.isRegularFile(json)) {
            return m;
        }
        JsonNode root = M.readTree(Files.readAllBytes(json));
        if (root == null || !root.isObject()) {
            return m;
        }
        m.available = true;
        m.floors = root.path("floors").asInt(0);
        m.voxelSize = root.path("voxel_size").asDouble(0.0);
        m.originOffset = readDoubles(root.get("origin_offset"));
        m.gridDims = readInts(root.get("grid_dims"));
        JsonNode slabs = root.get("floor_slabs");
        if (slabs != null && slabs.isArray()) {
            for (JsonNode n : slabs) {
                m.floorSlabs.add(n.asInt());
            }
        }
        return m;
    }

    private static double[] readDoubles(JsonNode arr) {
        double[] out = new double[]{0.0, 0.0, 0.0};
        if (arr != null && arr.isArray()) {
            for (int i = 0; i < 3 && i < arr.size(); i++) {
                out[i] = arr.get(i).asDouble(0.0);
            }
        }
        return out;
    }

    private static int[] readInts(JsonNode arr) {
        int[] out = new int[]{0, 0, 0};
        if (arr != null && arr.isArray()) {
            for (int i = 0; i < 3 && i < arr.size(); i++) {
                out[i] = arr.get(i).asInt();
            }
        }
        return out;
    }

    /** 便捷重载：直接从 ifc_output 目录读 semantic_info.json。 */
    public static BimMetadata readFromDir(Path dir) throws IOException {
        return read(dir.resolve("semantic_info.json"));
    }
}
