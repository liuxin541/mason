package com.masonfire.env;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

/**
 * environment-v1：环境建模的<b>唯一</b>对外契约载体。
 *
 * <p>阶段 1「三真相源收口」之前，环境信息散落在三处且互不知情：
 * <ol>
 *   <li>Python 离线管线产物 {@code ifc_output/{voxel_grid.voxel,semantic_info.json,building.glb}}
 *       —— 旧引擎拿体素跑仿真、前端拿 glb 画楼；</li>
 *   <li>Java {@code IfcSubsetImporter → BuildingGeometry} —— 新引擎 {@code /bimGeometry} 的只读 3D 增强层；</li>
 *   <li>{@code ScenarioConfig.grid} —— 新引擎真正跑仿真的 2D 网格。</li>
 * </ol>
 * 前端靠 {@code voxel_size} / {@code origin_offset} 手工对齐，切引擎时还可能读到全 0 桩。
 *
 * <p>现在两套 HTTP 服务各自在启动/重载时构造一份 {@code EnvironmentSpec}，
 * 由 {@link EnvironmentContract} 序列化为 {@code GET /environment}；
 * {@code /state} 中的 {@code voxelSize} / {@code originOffset} 也从同一实例派生。
 * 前端只读 {@code /environment}，不再直接 fetch 语义文件、不再从 {@code /state} 猜尺度。
 *
 * <p><b>边界</b>：本类只描述环境、不承载仿真状态；不修改冻结的
 * {@code scenario-config.schema.json} 与 {@code RunManifest}。3D 几何仍遵守
 * ifc-subset-v1 §7「不进入 Grid2D / FireModel / SmokeModel」。
 */
public final class EnvironmentSpec {

    public static final String SCHEMA = "environment-v1";
    public static final String MODEL_URL = "/ifc_output/building.glb";
    public static final String AXIS = "ifc-z-up";
    /**
     * 阶段 1「口径一次定死」：仿真网格是唯一权威尺度，BIM 体素只描述模型资产分辨率。
     * 任何需要在两者之间换算的地方都必须读 {@code world.scale}，不得再出现硬编码 0.25 / 0.5。
     */
    public static final String SCALE_POLICY = "sim-grid-authoritative";
    /** 契约载荷上限：超出只发计数与截断标记，避免 156×73×68 的体素把 JSON 撑爆。 */
    public static final int MAX_OBSTACLES = 4096;
    public static final int MAX_SOLIDS = 2000;

    /** 环境权威来源：bim-voxel（旧 MASON）/ ifc-subset / procedural-grid。 */
    public String source = "unknown";
    /** 阶段 2：产出这份契约的环境构件 id / 版本（components.env）。 */
    public String componentId = "";
    public String componentVersion = "";
    /** 环境输入的 SHA-256（BIM 分支为体素/IFC 文件，程序化分支为可通行集合指纹）。 */
    public String inputHash = "";

    // ---- grid：仿真网格（仿真唯一尺度） ----
    public int nx;
    public int ny;
    public int nz = 1;
    public double cellSizeM = 0.5;
    /** 仿真可见楼板 z 索引；新引擎单层 2D 恒为 [0]。 */
    public List<Integer> storeys = new ArrayList<Integer>();
    public List<int[]> exits = new ArrayList<int[]>();
    /** 静态不可通行 cell（[x,y,z]），与可通行集合互补；阶段 4 的 diff 只读这个口径。 */
    public List<int[]> obstacles = new ArrayList<int[]>();
    public int obstacleCount;
    public boolean obstaclesTruncated;
    public int passableCount;
    /** 可通行集合的 SHA-256，CI 门禁用；同一环境换渲染器不会改变它。 */
    public String passabilityHash = "";

    // ---- world：模型世界坐标 ----
    /** IFC Z-up 世界坐标下，体素 (0,0,0) 对应的位置；前端做 Y-Z 互换后平移 glTF。 */
    public double[] originOffset = {0.0, 0.0, 0.0};

    // ---- render：3D 渲染资产 ----
    public boolean modelAvailable;
    /** V3-8：渲染模型地址；默认 IFC glb，Blender 模型驱动场景指向 /models/<glb>。 */
    public String modelUrl = MODEL_URL;
    public double modelVoxelSize;
    public int[] modelGridDims = {0, 0, 0};
    public List<Integer> modelFloorSlabs = new ArrayList<Integer>();

    // ---- geometry：可选 3D 增强层（对应 /bimGeometry） ----
    public boolean geometryAvailable;
    public String geometrySchema;
    public String geometryInputHash;
    public int solidCount;
    public List<String> geometryStoreys = new ArrayList<String>();
    /** 结构化几何实体（仿真局部米坐标），供 ProceduralRenderer 直接拼 BufferGeometry。 */
    public List<EnvSolid> solids = new ArrayList<EnvSolid>();
    public boolean solidsTruncated;

    public List<String> warnings = new ArrayList<String>();

    /**
     * 构造基础契约：读取唯一的 {@code semantic_info.json}，检查 glb 是否存在。
     * 调用方随后填入仿真网格相关字段并调用 {@link #checkScale()}。
     */
    public static EnvironmentSpec create(String source, Path ifcOutputDir) {
        EnvironmentSpec s = new EnvironmentSpec();
        s.source = source;
        BimMetadata m;
        try {
            m = BimMetadata.readFromDir(ifcOutputDir);
        } catch (IOException e) {
            m = BimMetadata.absent();
            s.warnings.add("semantic_info.json 解析失败: " + e.getMessage());
        }
        if (m.available) {
            s.originOffset = m.originOffset.clone();
            s.modelVoxelSize = m.voxelSize;
            s.modelGridDims = m.gridDims.clone();
            s.modelFloorSlabs.addAll(m.floorSlabs);
        } else {
            s.warnings.add("semantic_info.json 不可用：originOffset 回退 [0,0,0]，楼体可能与仿真网格不对齐");
        }
        s.modelAvailable = Files.isRegularFile(ifcOutputDir.resolve("building.glb"));
        if (!s.modelAvailable) {
            s.warnings.add("building.glb 缺失：回退方块渲染");
        }
        return s;
    }

    public static Path defaultBimDir() {
        return Paths.get("ifc_output");
    }

    /**
     * 显式声明「仿真尺度 ≠ BIM 体素尺度」这一事实，不再让前端静默猜测。
     * 两个引擎的网格分辨率本就不同（旧 156×73×68@0.25，新 1F 平面@0.5），
     * 契约负责把差异说清楚，而不是强行把数值改成一样。
     */
    public void checkScale() {
        if (modelVoxelSize > 0.0 && Math.abs(cellSizeM - modelVoxelSize) > 1e-9) {
            warnings.add("仿真 cellSizeM=" + cellSizeM + " 与 BIM 体素尺寸 " + modelVoxelSize
                    + " 不同：按 " + SCALE_POLICY + " 口径，1 仿真 cell = "
                    + String.format(java.util.Locale.ROOT, "%.4f", voxelPerSimCell())
                    + " 个 BIM 体素，见 world.scale");
        }
    }

    /** 唯一换算：1 个仿真 cell 等于几个 BIM 体素（0.5 / 0.25 = 2）。 */
    public double voxelPerSimCell() {
        return modelVoxelSize > 0.0 ? cellSizeM / modelVoxelSize : 1.0;
    }

    /** 唯一换算：1 个 BIM 体素等于几个仿真 cell（0.25 / 0.5 = 0.5）。 */
    public double simCellsPerVoxel() {
        return modelVoxelSize > 0.0 && cellSizeM > 0.0 ? modelVoxelSize / cellSizeM : 1.0;
    }

    /**
     * 由可通行位图封印契约的拓扑段：obstacles / passableCount / passabilityHash。
     * 三个 provider 都调这一个方法，阶段 4 的 diff 因此拿到的是同一口径、同一哈希算法。
     */
    public void sealPassability(boolean[] passable, int ax, int ay) {
        obstacles.clear();
        obstacleCount = 0;
        passableCount = 0;
        obstaclesTruncated = false;
        java.security.MessageDigest md;
        try {
            md = java.security.MessageDigest.getInstance("SHA-256");
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
        java.nio.ByteBuffer buf = java.nio.ByteBuffer.allocate(4);
        for (int y = 0; y < ay; y++) {
            for (int x = 0; x < ax; x++) {
                int idx = y * ax + x;
                boolean p = idx < passable.length && passable[idx];
                if (p) {
                    passableCount++;
                    buf.clear();
                    buf.putInt(idx);
                    md.update(buf.array());
                } else {
                    obstacleCount++;
                    if (obstacles.size() < MAX_OBSTACLES) {
                        obstacles.add(new int[]{x, y, 0});
                    } else {
                        obstaclesTruncated = true;
                    }
                }
            }
        }
        byte[] digest = md.digest();
        StringBuilder sb = new StringBuilder(digest.length * 2);
        for (byte b : digest) {
            sb.append(Character.forDigit((b >>> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        passabilityHash = sb.toString();
    }

    /** 便捷重载：直接吃仿真 Grid2D 的静态可通行性。 */
    public void sealFromGrid(com.masonfire.grid.Grid2D grid) {
        if (grid == null) {
            sealPassability(new boolean[0], 0, 0);
            return;
        }
        boolean[] bits = new boolean[grid.size()];
        for (int i = 0; i < bits.length; i++) {
            bits[i] = grid.isStaticallyPassable(i);
        }
        sealPassability(bits, grid.nx(), grid.ny());
    }

    /** 矩形实体多边形（4 点，逆时针），坐标为仿真局部米。 */
    public static double[] rectPolygon(double x, double y, double w, double h) {
        return new double[]{x, y, x + w, y, x + w, y + h, x, y + h};
    }

    /** 追加几何实体；{@code solidCount} 记总数，列表只保留前 MAX_SOLIDS 个。 */
    public void addSolid(EnvSolid solid) {
        solidCount++;
        if (solids.size() < MAX_SOLIDS) {
            solids.add(solid);
        } else {
            solidsTruncated = true;
        }
    }
}
