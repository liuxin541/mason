package com.masonfire.env;

import com.masonfire.grid.Grid2D;

import java.util.ArrayList;
import java.util.List;

/** 三个环境构件共用的纯函数（阶段 2）。不放进接口，避免污染构件契约。 */
final class EnvironmentSupport {

    /** 程序化墙体默认层高（米）。 */
    static final double WALL_HEIGHT_M = 2.8;

    private EnvironmentSupport() {
    }

    /** 构造一份已填好通用字段的契约；provider 只需再填拓扑与几何。 */
    static EnvironmentSpec base(EnvironmentInput in, String source) {
        EnvironmentSpec s = EnvironmentSpec.create(source, in.bimDir);
        s.nx = in.nx();
        s.ny = in.ny();
        s.nz = 1;
        s.cellSizeM = in.cellSizeM();
        // grid.storeys 是「仿真可见楼板 z 索引」：有 Grid2D 的新引擎恒为单层 [0]；
        // IFC 几何的 5 个楼层名属于 geometry.storeys，不能混进仿真网格口径。
        // 旧引擎没有 Grid2D，才用 semantic_info.floor_slabs 的体素 z 索引。
        if (in.grid != null) {
            s.storeys.add(0);
        } else if (!in.metadata.floorSlabs.isEmpty()) {
            s.storeys.addAll(in.metadata.floorSlabs);
        } else {
            s.storeys.add(0);
        }
        s.exits.addAll(in.exitCells());
        s.inputHash = in.cfg == null || in.cfg.inputHash == null ? "" : in.cfg.inputHash;
        // 网格里标出的 EXIT 优先于配置重复项，避免同一出口出现两套坐标。
        Grid2D g = in.grid;
        if (g != null) {
            s.exits.clear();
            for (int i = 0; i < g.size(); i++) {
                if (g.cellTypeAt(i) == Grid2D.EXIT) {
                    s.exits.add(new int[]{g.ix(i), g.iy(i), 0});
                }
            }
        }
        return s;
    }

    /** 仿真权威网格的静态可通行 cell 索引（升序，已归一化到契约 nx×ny）。 */
    static int[] gridPassable(EnvironmentInput in) {
        Grid2D g = in.grid == null ? in.derivedGrid() : in.grid;
        return normalize(bitsFromGrid(g), g.nx(), g.ny(), in.nx(), in.ny());
    }

    /**
     * 把任意分辨率的可通行位图归一化到 {@code nx × ny} 仿真网格（中心点最近邻），
     * 返回升序、去重的 cell 索引。阶段 4 的跨后端 diff 全靠这一步把 0.25 与 0.5 放到同一把尺上。
     */
    static int[] normalize(boolean[] bits, int bw, int bh, int nx, int ny) {
        if (bits == null || bw <= 0 || bh <= 0 || nx <= 0 || ny <= 0) {
            return new int[0];
        }
        List<Integer> out = new ArrayList<Integer>();
        for (int y = 0; y < ny; y++) {
            int sy = Math.min(bh - 1, (int) Math.floor((y + 0.5) * bh / ny));
            for (int x = 0; x < nx; x++) {
                int sx = Math.min(bw - 1, (int) Math.floor((x + 0.5) * bw / nx));
                int idx = sy * bw + sx;
                if (idx < bits.length && bits[idx]) {
                    out.add(y * nx + x);
                }
            }
        }
        int[] result = new int[out.size()];
        for (int i = 0; i < result.length; i++) {
            result[i] = out.get(i).intValue();
        }
        return result;
    }

    /** 由位图构造一份与网格同构的可通行布尔数组（供 sealPassability / diff 复用）。 */
    static boolean[] bitsFromGrid(Grid2D g) {
        boolean[] bits = new boolean[g.size()];
        for (int i = 0; i < bits.length; i++) {
            bits[i] = g.isStaticallyPassable(i);
        }
        return bits;
    }

    /**
     * 把不可通行 cell 贪心合并成矩形实体（Java 程序化建模的核心）。
     * 输出坐标是<b>仿真局部米</b>，与 originOffset 无关，前端可直接使用。
     * 结果只依赖 cellType 位图，因此可哈希、可单测、可复现。
     */
    static void addWallSolids(EnvironmentSpec s, boolean[] passable, int nx, int ny, double cellSizeM) {
        if (nx <= 0 || ny <= 0) return;
        boolean[] used = new boolean[nx * ny];
        for (int y = 0; y < ny; y++) {
            for (int x = 0; x < nx; x++) {
                int start = y * nx + x;
                if (used[start] || (start < passable.length && passable[start])) continue;
                int w = 1;
                while (x + w < nx) {
                    int p = y * nx + x + w;
                    if (used[p] || (p < passable.length && passable[p])) break;
                    w++;
                }
                int h = 1;
                outer:
                while (y + h < ny) {
                    for (int k = 0; k < w; k++) {
                        int p = (y + h) * nx + x + k;
                        if (used[p] || (p < passable.length && passable[p])) break outer;
                    }
                    h++;
                }
                for (int dy = 0; dy < h; dy++) {
                    for (int dx = 0; dx < w; dx++) {
                        used[(y + dy) * nx + x + dx] = true;
                    }
                }
                s.addSolid(new EnvSolid("wall", "1F", 0.0, WALL_HEIGHT_M,
                        EnvironmentSpec.rectPolygon(x * cellSizeM, y * cellSizeM,
                                w * cellSizeM, h * cellSizeM)));
            }
        }
        // 楼板：让程序化视图不只是"几堵墙"。
        s.addSolid(new EnvSolid("slab", "1F", -0.12, 0.12,
                EnvironmentSpec.rectPolygon(0.0, 0.0, nx * cellSizeM, ny * cellSizeM)));
    }

    /** 出口标记（与 addWallSolids 分离，便于体素后端使用自己的分辨率）。 */
    static void addExitSolids(EnvironmentSpec s, double cellSizeM) {
        for (int[] e : s.exits) {
            s.addSolid(new EnvSolid("exit", "1F", 0.0, WALL_HEIGHT_M,
                    EnvironmentSpec.rectPolygon(e[0] * cellSizeM, e[1] * cellSizeM,
                            cellSizeM, cellSizeM)));
        }
    }
}
