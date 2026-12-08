package com.masonfire.env;

import com.masonfire.bim.BuildingGeometry;
import com.masonfire.bim.Solid3D;
import com.masonfire.bim.Storey;
import com.masonfire.config.ConfigException;
import com.masonfire.grid.Grid2D;

/**
 * 环境构件 ①：IFC 子集几何（{@code ifc-subset-v1}，新引擎默认）。
 *
 * <p>几何来自 {@code IfcSubsetImporter → BuildingGeometry} 的 solids 表，拓扑来自
 * {@link Grid2D}（PlanExtractor 的 2D 提取结果）。两者都在 provider 内转成同一坐标系后发布，
 * 前端不再需要自己把 IFC 世界坐标与仿真 cell 对齐。
 *
 * <p>无 IFC 几何时自动降级为程序化格子楼体（FR-05）：契约结构不变，只是 source 与 solids 变化，
 * 前端与 CI 都不需要分支处理。
 */
public final class IfcSubsetEnvironmentProvider implements EnvironmentProvider {

    public static final String ID = "ifc-subset-v1";
    public static final String VERSION = "1.0";

    @Override public String id() { return ID; }
    @Override public String version() { return VERSION; }

    @Override
    public EnvironmentSpec describe(EnvironmentInput in) throws ConfigException {
        EnvironmentSpec s = EnvironmentSupport.base(in, "ifc-subset");
        Grid2D g = in.grid == null ? in.derivedGrid() : in.grid;
        int[] simCells = EnvironmentSupport.normalize(
                EnvironmentSupport.bitsFromGrid(g), g.nx(), g.ny(), s.nx, s.ny);
        boolean[] bits = new boolean[Math.max(1, s.nx * s.ny)];
        for (int idx : simCells) {
            if (idx < bits.length) bits[idx] = true;
        }
        s.sealPassability(bits, Math.max(1, s.nx), Math.max(1, s.ny));

        BuildingGeometry geom = in.geometry;
        if (geom != null && geom.has3D()) {
            s.geometryAvailable = true;
            s.geometrySchema = geom.schema();
            s.geometryInputHash = geom.inputHash();
            for (Storey st : geom.storeys()) {
                s.geometryStoreys.add(st.name);
            }
            double ox = s.originOffset.length > 0 ? s.originOffset[0] : 0.0;
            double oy = s.originOffset.length > 1 ? s.originOffset[1] : 0.0;
            double oz = s.originOffset.length > 2 ? s.originOffset[2] : 0.0;
            for (Solid3D so : geom.solids()) {
                double[] poly = new double[so.polygonXY.length];
                for (int i = 0; i + 1 < poly.length; i += 2) {
                    poly[i] = so.polygonXY[i] - ox;
                    poly[i + 1] = so.polygonXY[i + 1] - oy;
                }
                s.addSolid(new EnvSolid(so.kind, so.storey, so.baseZ - oz, so.heightM, poly));
            }
        } else {
            s.geometryAvailable = true;
            s.geometrySchema = "procedural-grid-v1";
            s.geometryStoreys.add("1F");
            s.warnings.add("IFC 3D 几何不可用：ifc-subset 构件已降级为程序化格子楼体（拓扑仍来自仿真网格）");
            EnvironmentSupport.addWallSolids(s, bits, s.nx, s.ny, s.cellSizeM);
            EnvironmentSupport.addExitSolids(s, s.cellSizeM);
        }
        s.checkScale();
        return s;
    }

    @Override
    public int[] passableCells(EnvironmentInput in) {
        return EnvironmentSupport.gridPassable(in);
    }
}
