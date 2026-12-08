package com.masonfire.env;

import com.masonfire.config.ConfigException;
import com.masonfire.grid.Grid2D;

/**
 * 环境构件 ③：纯 Java 程序化格子楼体（{@code procedural-grid-v1}）。
 *
 * <p>不依赖 IFC、不依赖体素文件、不依赖 3.9MB 的 glb。输入只有 {@link Grid2D} 的位图 +
 * {@code world.scale.cellSizeM}，输出确定性的墙体 / 楼板 / 出口实体与可通行集合：
 * <ul>
 *   <li><b>同源</b>：拓扑与几何一次生成，仿真和渲染读同一份，结构上不可能漂；</li>
 *   <li><b>可复现</b>：结果可单测、可哈希、可进 CI；</li>
 *   <li><b>可降级</b>：没有 BIM 资产时前端仍有一栋等价格子楼，不再白屏。</li>
 * </ul>
 *
 * <p>这是与 BIM 并列的<b>可选后端</b>，不是替代品：BIM 的价值是真实建筑语义与视觉保真，
 * 程序化补的是拓扑一致与可复现。两者都不写回仿真状态。
 */
public final class ProceduralEnvironmentProvider implements EnvironmentProvider {

    public static final String ID = "procedural-grid-v1";
    public static final String VERSION = "1.0";

    @Override public String id() { return ID; }
    @Override public String version() { return VERSION; }

    @Override
    public EnvironmentSpec describe(EnvironmentInput in) throws ConfigException {
        EnvironmentSpec s = EnvironmentSupport.base(in, "procedural-grid");
        Grid2D g = in.grid == null ? in.derivedGrid() : in.grid;
        int nx = Math.max(1, s.nx);
        int ny = Math.max(1, s.ny);
        int[] cells = EnvironmentSupport.normalize(
                EnvironmentSupport.bitsFromGrid(g), g.nx(), g.ny(), nx, ny);
        boolean[] flat = new boolean[nx * ny];
        for (int idx : cells) {
            if (idx >= 0 && idx < flat.length) flat[idx] = true;
        }
        s.sealPassability(flat, nx, ny);

        EnvironmentSupport.addWallSolids(s, flat, nx, ny, s.cellSizeM);
        EnvironmentSupport.addExitSolids(s, s.cellSizeM);
        s.geometryAvailable = true;
        s.geometrySchema = ID;
        s.geometryStoreys.add("1F");
        // 可复现输入指纹：几何完全由 (nx,ny,cellSize,可通行集合) 决定。
        if (s.inputHash == null || s.inputHash.isEmpty()) {
            s.inputHash = "procedural:" + nx + "x" + ny + "@" + s.cellSizeM + ":" + s.passabilityHash;
        }
        s.checkScale();
        return s;
    }

    @Override
    public int[] passableCells(EnvironmentInput in) {
        return EnvironmentSupport.gridPassable(in);
    }
}
