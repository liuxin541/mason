package com.masonfire.env;

import com.masonfire.bim.BuildingGeometry;
import com.masonfire.config.ScenarioConfig;
import com.masonfire.grid.Grid2D;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 环境构件的统一输入视图（阶段 2）。
 *
 * <p>三个 provider 都只看这一个对象，不再各自去读文件、猜尺度、遍历 Spring/ServiceLoader。
 * 老引擎没有 {@link Grid2D}（它是 MASON 的 3D IntGrid3D），因此 {@code grid} 允许为 null，
 * 由 {@link #derivedGrid()} 从体素脚层切片派生一张等价格子供程序化几何与 diff 使用。
 *
 * <p><b>只读约束</b>：本类与所有 provider 都不得修改 {@code cfg} / {@code grid} 的仿真状态，
 * 环境构件是纯派生物（ifc-subset-v1 §7「3D 不写回仿真状态」）。
 */
public final class EnvironmentInput {

    public final ScenarioConfig cfg;
    public final Grid2D grid;
    public final BuildingGeometry geometry;
    public final Path bimDir;
    public final BimMetadata metadata;

    private VoxelVolume voxel;
    private boolean voxelLoaded;
    private Grid2D fallbackGrid;

    public EnvironmentInput(ScenarioConfig cfg, Grid2D grid, BuildingGeometry geometry, Path bimDir) {
        this.cfg = cfg;
        this.grid = grid;
        this.geometry = geometry;
        this.bimDir = bimDir == null ? EnvironmentSpec.defaultBimDir() : bimDir;
        this.metadata = readMetadata(this.bimDir);
    }

    private static BimMetadata readMetadata(Path dir) {
        try {
            return BimMetadata.readFromDir(dir);
        } catch (IOException e) {
            return BimMetadata.absent();
        }
    }

    /** 仿真网格的列数（权威口径：grid &gt; cfg.grid &gt; BIM 体素 dims）。 */
    public int nx() {
        if (grid != null) return grid.nx();
        if (cfg != null && cfg.grid != null && cfg.grid.nx != null) return cfg.grid.nx.intValue();
        return metadata.available ? metadata.gridDims[0] : 0;
    }

    public int ny() {
        if (grid != null) return grid.ny();
        if (cfg != null && cfg.grid != null && cfg.grid.ny != null) return cfg.grid.ny.intValue();
        return metadata.available ? metadata.gridDims[1] : 0;
    }

    /** 仿真 cell 边长（米）：唯一权威值，0.25 / 0.5 的分歧由 scale 段显式换算，不再混用。 */
    public double cellSizeM() {
        if (cfg != null && cfg.grid != null && cfg.grid.cellSizeM > 0.0) return cfg.grid.cellSizeM;
        return 0.5;
    }

    /** 配置里声明的出口 cell（BIM 场景与内联场景通用）。 */
    public List<int[]> exitCells() {
        List<int[]> out = new ArrayList<int[]>();
        if (cfg != null) {
            for (ScenarioConfig.Exit e : cfg.exits) {
                if (e != null && e.enabled && e.cells != null) {
                    for (int[] c : e.cells) {
                        if (c != null && c.length >= 2) out.add(new int[]{c[0], c[1], 0});
                    }
                }
            }
        }
        return out;
    }

    /** 懒加载体素文件；缺失返回 null（不抛异常，保持 FR-05 降级）。 */
    public VoxelVolume voxel() {
        if (!voxelLoaded) {
            voxelLoaded = true;
            try {
                voxel = VoxelVolume.read(bimDir.resolve("voxel_grid.voxel"));
            } catch (IOException e) {
                voxel = null;
            }
        }
        return voxel;
    }

    /**
     * 无仿真 Grid2D 时的等价格子：从体素脚层切片派生，供程序化几何与阶段 4 diff 使用。
     * 没有任何体素数据时退化为配置声明的矩形网格。
     */
    public Grid2D derivedGrid() {
        if (grid != null) return grid;
        if (fallbackGrid != null) return fallbackGrid;
        VoxelVolume v = voxel();
        if (v != null && v.width <= Grid2D.HARD_MAX_NX && v.height <= Grid2D.HARD_MAX_NY) {
            Grid2D g = new Grid2D(v.width, v.height);
            int exits = 0;
            for (int y = 0; y < v.height; y++) {
                for (int x = 0; x < v.width; x++) {
                    int t = v.typeAt(x, y, v.groundSlice(metadata.floorSlabs));
                    if (VoxelVolume.isBlocking(t)) {
                        g.setCellType(x, y, Grid2D.IMPASSABLE);
                    } else if (t == VoxelVolume.TYPE_EXIT) {
                        g.setCellType(x, y, Grid2D.EXIT);
                        exits++;
                    } else {
                        g.setCellType(x, y, Grid2D.FLOOR);
                    }
                }
            }
            if (exits == 0) {
                // 体素文件没有显式出口标记：保持 FLOOR，避免 firstInvalidExit 误报
                for (int i = 0; i < g.size(); i++) {
                    if (g.cellTypeAt(i) == Grid2D.EXIT) g.setCellTypeAt(i, Grid2D.FLOOR);
                }
            }
            fallbackGrid = g;
        } else {
            fallbackGrid = Grid2D.rectangle(Math.max(4, nx()), Math.max(4, ny()));
        }
        return fallbackGrid;
    }
}
