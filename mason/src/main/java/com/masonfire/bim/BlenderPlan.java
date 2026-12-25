package com.masonfire.bim;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.ArrayList;
import java.util.List;

/**
 * V3-8：Blender 导出模型驱动的 2D 仿真平面（{@code blender-plan-v1}）。
 *
 * <p>由 {@code web/scripts/glb-plan.mjs} 读取 GLB 节点语义（Exterior_Walls / Interior_Walls_Lx /
 * Doors_L*_* / Exit_Door_*）生成，作为 {@code json-geometry-v1} 场景的几何 sidecar
 * （{@code building.bimPath}）。不新增冻结 Schema 字段：
 * <ul>
 *   <li>{@link #obstacles}：ny 行 × nx 字符（'1'=墙体/不可通行，'0'=可通行），与仿真网格 1:1；</li>
 *   <li>{@link #modelUrl}：同源 3D 模型地址；环境契约用它对齐渲染资产与仿真网格；</li>
 *   <li>exits / fireCell / spawnCells 仅作生成记录与复核，仿真实际读取场景 JSON 的 exits/agents。</li>
 * </ul>
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class BlenderPlan {

    public static final String SCHEMA = "blender-plan-v1";

    public String schema;
    public String sourceModel;
    public String modelUrl;
    public String storey;
    public int nx;
    public int ny;
    public double cellSizeM;
    public double[] originM;
    public List<String> obstacles = new ArrayList<String>();
    public List<ExitDef> exits = new ArrayList<ExitDef>();
    public int[] fireCell;
    public List<int[]> spawnCells = new ArrayList<int[]>();

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class ExitDef {
        public String exitId;
        public String label;
        public List<int[]> cells = new ArrayList<int[]>();
    }

    public boolean isWall(int x, int y) {
        if (obstacles == null || y < 0 || y >= obstacles.size()) {
            return true;
        }
        String row = obstacles.get(y);
        if (row == null || x < 0 || x >= row.length()) {
            return true;
        }
        return row.charAt(x) == '1';
    }

    /** 校验结构自洽（与 cfg.grid 一致、行串完整）；错误信息用于 CFG-001。 */
    public String validateAgainst(int cfgNx, int cfgNy, double cfgCellSizeM) {
        if (!SCHEMA.equals(schema)) {
            return "schema must be " + SCHEMA + ", got " + schema;
        }
        if (nx != cfgNx || ny != cfgNy) {
            return "grid size " + nx + "x" + ny + " mismatches cfg.grid " + cfgNx + "x" + cfgNy;
        }
        if (cellSizeM <= 0 || Math.abs(cellSizeM - cfgCellSizeM) > 1e-9) {
            return "cellSizeM " + cellSizeM + " mismatches cfg.grid.cellSizeM " + cfgCellSizeM;
        }
        if (obstacles == null || obstacles.size() != ny) {
            return "obstacles rows must equal ny=" + ny;
        }
        for (int y = 0; y < ny; y++) {
            String row = obstacles.get(y);
            if (row == null || row.length() != nx) {
                return "obstacles row " + y + " length must equal nx=" + nx;
            }
            for (int x = 0; x < nx; x++) {
                char c = row.charAt(x);
                if (c != '0' && c != '1') {
                    return "obstacles row " + y + " col " + x + " must be '0' or '1'";
                }
            }
        }
        if (modelUrl == null || modelUrl.trim().isEmpty()) {
            return "modelUrl is required";
        }
        return null;
    }
}