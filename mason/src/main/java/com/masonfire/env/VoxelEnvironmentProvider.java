package com.masonfire.env;

import com.masonfire.config.ConfigException;
import com.masonfire.grid.Grid2D;

/**
 * 环境构件 ②：Python BIM 管线的 3D 体素（{@code bim-voxel-v1}，旧 MASON 引擎默认）。
 *
 * <p>直接读 {@link VoxelVolume} 的脚层切片，把 WALL / COLUMN / WINDOW 视为障碍，
 * 再按 {@code world.scale} 的 {@code simCellsPerVoxel} 归一化到仿真网格。
 * 这就是「0.25 体素 ↔ 0.5 仿真 cell」唯一发生换算的地方。
 *
 * <p>体素文件缺失时降级到 {@link Grid2D}（与程序化构件同源），服务不中断。
 */
public final class VoxelEnvironmentProvider implements EnvironmentProvider {

    public static final String ID = "bim-voxel-v1";
    public static final String VERSION = "1.0";

    @Override public String id() { return ID; }
    @Override public String version() { return VERSION; }

    @Override
    public EnvironmentSpec describe(EnvironmentInput in) throws ConfigException {
        EnvironmentSpec s = EnvironmentSupport.base(in, "bim-voxel");
        VoxelVolume v = in.voxel();
        s.geometryAvailable = true;
        s.geometrySchema = "bim-voxel-v1";
        s.geometryStoreys.add("1F");

        if (v == null) {
            s.warnings.add("voxel_grid.voxel 不可用：环境契约回退到仿真网格的派生拓扑");
            Grid2D g = in.derivedGrid();
            int[] cells = EnvironmentSupport.normalize(
                    EnvironmentSupport.bitsFromGrid(g), g.nx(), g.ny(), s.nx, s.ny);
            boolean[] flat = toBitmap(cells, s.nx, s.ny);
            s.sealPassability(flat, s.nx, s.ny);
            EnvironmentSupport.addWallSolids(s, flat, s.nx, s.ny, s.cellSizeM);
            EnvironmentSupport.addExitSolids(s, s.cellSizeM);
            s.checkScale();
            return s;
        }

        int z = v.groundSlice(in.metadata.floorSlabs);
        boolean[] slice = v.passableSlice(z);
        int nx = Math.max(1, s.nx);
        int ny = Math.max(1, s.ny);
        int[] mapped = EnvironmentSupport.normalize(slice, v.width, v.height, nx, ny);
        boolean[] flat = toBitmap(mapped, nx, ny);
        s.sealPassability(flat, nx, ny);

        // 体素墙按自身 0.25m 分辨率合并成矩形实体；与仿真 cell 的物理米坐标天然对齐。
        // 注意 addWallSolids 吃的是「可通行位图」，这里直接传脚层切片。
        s.inputHash = in.cfg == null || in.cfg.inputHash == null ? "" : in.cfg.inputHash;
        if (s.inputHash.isEmpty()) {
            s.inputHash = "voxel:" + v.width + "x" + v.height + "x" + v.depth + "@" + v.voxelSize;
        }
        addVoxelWalls(s, slice, v);
        s.checkScale();
        return s;
    }

    private static boolean[] toBitmap(int[] cells, int nx, int ny) {
        boolean[] out = new boolean[Math.max(1, nx * ny)];
        for (int idx : cells) {
            if (idx >= 0 && idx < out.length) out[idx] = true;
        }
        return out;
    }

    /**
     * 与 {@link EnvironmentSupport#addWallSolids} 同构，但只吃体素切片、不画出口标记
     * （出口坐标是仿真 cell 口径，混进体素分辨率会错位）。
     */
    private static void addVoxelWalls(EnvironmentSpec s, boolean[] passable, VoxelVolume v) {
        int nx = v.width;
        int ny = v.height;
        boolean[] used = new boolean[nx * ny];
        for (int y = 0; y < ny; y++) {
            for (int x = 0; x < nx; x++) {
                int start = y * nx + x;
                if (used[start] || passable[start]) continue;
                int w = 1;
                while (x + w < nx) {
                    int p = start + w;
                    if (used[p] || passable[p]) break;
                    w++;
                }
                int h = 1;
                outer:
                while (y + h < ny) {
                    for (int k = 0; k < w; k++) {
                        int p = (y + h) * nx + x + k;
                        if (used[p] || passable[p]) break outer;
                    }
                    h++;
                }
                for (int dy = 0; dy < h; dy++) {
                    for (int dx = 0; dx < w; dx++) {
                        used[(y + dy) * nx + x + dx] = true;
                    }
                }
                s.addSolid(new EnvSolid("wall", "1F", 0.0, EnvironmentSupport.WALL_HEIGHT_M,
                        EnvironmentSpec.rectPolygon(x * v.voxelSize, y * v.voxelSize,
                                w * v.voxelSize, h * v.voxelSize)));
            }
        }
        s.addSolid(new EnvSolid("slab", "1F", -0.12, 0.12,
                EnvironmentSpec.rectPolygon(0.0, 0.0, nx * v.voxelSize, ny * v.voxelSize)));
    }

    @Override
    public int[] passableCells(EnvironmentInput in) {
        VoxelVolume v = in.voxel();
        if (v == null) {
            return EnvironmentSupport.gridPassable(in);
        }
        boolean[] slice = v.passableSlice(v.groundSlice(in.metadata.floorSlabs));
        return EnvironmentSupport.normalize(slice, v.width, v.height,
                Math.max(1, in.nx()), Math.max(1, in.ny()));
    }
}
