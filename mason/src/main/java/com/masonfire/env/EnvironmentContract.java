package com.masonfire.env;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * environment-v1 的<b>唯一</b>序列化实现。
 *
 * <p>老引擎 {@code sim.app.fireescape.FireEscapeHttpServer} 与新引擎
 * {@code com.masonfire.server.SimHttpServer} 都只负责构造 {@link EnvironmentSpec}，
 * 再调用本类输出 JSON，从而保证两端字段集合、命名与嵌套结构完全一致。
 * 契约是只读派生物：修改它不会改动仿真状态，也不触碰冻结 Schema。
 */
public final class EnvironmentContract {

    private EnvironmentContract() {
    }

    public static ObjectNode toJson(ObjectMapper mapper, EnvironmentSpec s) {
        ObjectNode root = mapper.createObjectNode();
        root.put("schema", EnvironmentSpec.SCHEMA);
        root.put("source", s.source);
        root.put("inputHash", s.inputHash == null ? "" : s.inputHash);
        ObjectNode component = mapper.createObjectNode();
        component.put("id", s.componentId == null ? "" : s.componentId);
        component.put("version", s.componentVersion == null ? "" : s.componentVersion);
        component.put("policy", EnvironmentSpec.SCALE_POLICY);
        root.set("component", component);

        ObjectNode grid = mapper.createObjectNode();
        grid.put("nx", s.nx);
        grid.put("ny", s.ny);
        grid.put("nz", s.nz);
        grid.put("cellSizeM", s.cellSizeM);
        ArrayNode storeys = mapper.createArrayNode();
        for (Integer z : s.storeys) {
            storeys.add(z == null ? 0 : z.intValue());
        }
        grid.set("storeys", storeys);
        ArrayNode exits = mapper.createArrayNode();
        for (int[] e : s.exits) {
            ObjectNode o = mapper.createObjectNode();
            o.put("x", e.length > 0 ? e[0] : 0);
            o.put("y", e.length > 1 ? e[1] : 0);
            o.put("z", e.length > 2 ? e[2] : 0);
            exits.add(o);
        }
        grid.set("exits", exits);
        ArrayNode obstacles = mapper.createArrayNode();
        for (int[] o : s.obstacles) {
            ArrayNode c = obstacles.addArray();
            c.add(o.length > 0 ? o[0] : 0);
            c.add(o.length > 1 ? o[1] : 0);
            c.add(o.length > 2 ? o[2] : 0);
        }
        grid.set("obstacles", obstacles);
        grid.put("obstacleCount", s.obstacleCount);
        grid.put("obstaclesTruncated", s.obstaclesTruncated);
        grid.put("passableCount", s.passableCount);
        grid.put("passabilityHash", s.passabilityHash == null ? "" : s.passabilityHash);
        root.set("grid", grid);

        ObjectNode world = mapper.createObjectNode();
        ArrayNode oo = mapper.createArrayNode();
        for (int i = 0; i < 3; i++) {
            oo.add(s.originOffset.length > i ? s.originOffset[i] : 0.0);
        }
        world.set("originOffset", oo);
        world.put("axis", EnvironmentSpec.AXIS);
        // 阶段 1：0.25 / 0.5 的唯一换算口径。前端与 CI 只读这里，不许再硬编码尺度。
        ObjectNode scale = mapper.createObjectNode();
        scale.put("policy", EnvironmentSpec.SCALE_POLICY);
        scale.put("cellSizeM", s.cellSizeM);
        scale.put("modelVoxelSizeM", s.modelVoxelSize);
        scale.put("voxelsPerSimCell", s.voxelPerSimCell());
        scale.put("simCellsPerVoxel", s.simCellsPerVoxel());
        world.set("scale", scale);
        root.set("world", world);

        ObjectNode render = mapper.createObjectNode();
        render.put("modelUrl", s.modelUrl == null || s.modelUrl.isEmpty() ? EnvironmentSpec.MODEL_URL : s.modelUrl);
        render.put("modelAvailable", s.modelAvailable);
        render.put("modelVoxelSize", s.modelVoxelSize);
        ArrayNode dims = mapper.createArrayNode();
        for (int i = 0; i < 3; i++) {
            dims.add(s.modelGridDims.length > i ? s.modelGridDims[i] : 0);
        }
        render.set("modelGridDims", dims);
        ArrayNode slabs = mapper.createArrayNode();
        for (Integer z : s.modelFloorSlabs) {
            slabs.add(z == null ? 0 : z.intValue());
        }
        render.set("modelFloorSlabs", slabs);
        root.set("render", render);

        ObjectNode geometry = mapper.createObjectNode();
        geometry.put("available", s.geometryAvailable);
        if (s.geometrySchema == null) {
            geometry.putNull("schema");
        } else {
            geometry.put("schema", s.geometrySchema);
        }
        if (s.geometryInputHash == null) {
            geometry.putNull("inputHash");
        } else {
            geometry.put("inputHash", s.geometryInputHash);
        }
        geometry.put("solidCount", s.solidCount);
        ArrayNode gStoreys = mapper.createArrayNode();
        for (String name : s.geometryStoreys) {
            gStoreys.add(name);
        }
        geometry.set("storeys", gStoreys);
        // 阶段 2/3：三种环境构件都产出同构 solids[]，ProceduralRenderer 直接消费。
        ArrayNode solids = mapper.createArrayNode();
        for (EnvSolid so : s.solids) {
            ObjectNode o = solids.addObject();
            o.put("kind", so.kind);
            o.put("storey", so.storey);
            o.put("baseZ", so.baseZ);
            o.put("heightM", so.heightM);
            ArrayNode poly = o.putArray("polygonXY");
            for (double v : so.polygonXY) {
                poly.add(v);
            }
        }
        geometry.set("solids", solids);
        geometry.put("solidsTruncated", s.solidsTruncated);
        root.set("geometry", geometry);

        ArrayNode warnings = mapper.createArrayNode();
        for (String w : s.warnings) {
            warnings.add(w);
        }
        root.set("warnings", warnings);

        ObjectNode links = mapper.createObjectNode();
        links.put("state", "/state");
        links.put("bimGeometry", "/bimGeometry");
        links.put("semanticInfo", "/ifc_output/semantic_info.json");
        root.set("links", links);
        return root;
    }
}
