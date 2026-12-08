package com.masonfire.bim;

import com.masonfire.grid.Grid2D;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 目标楼层 2D 提取（B3）：{@link BuildingGeometry} → {@link Grid2D} + 出口候选 + 燃料覆盖。
 *
 * <p>规则见 docs/spec/ifc-subset-v1.md §5。本类<b>只读 2D 字段</b>（墙段 / 门 / 楼板轮廓），
 * 完全不消费 {@link BuildingGeometry#solids()} 的 3D 表，因此
 * {@code without3D()} 提取结果逐 cell 相同（B4「3D 不写回仿真状态」的可测判据）。
 */
public final class PlanExtractor {

    /** 包围盒外留白（cell）。 */
    private static final int MARGIN = 2;

    private PlanExtractor() {
    }

    public static final class Options {
        public final String storeyName;
        public final double cellSizeM;
        public final int gridMaxX;
        public final int gridMaxY;
        public final double originX;
        public final double originY;
        public final int maxExits;

        public Options(String storeyName, double cellSizeM,
                       int gridMaxX, int gridMaxY,
                       double originX, double originY, int maxExits) {
            this.storeyName = storeyName;
            this.cellSizeM = cellSizeM;
            this.gridMaxX = gridMaxX;
            this.gridMaxY = gridMaxY;
            this.originX = originX;
            this.originY = originY;
            this.maxExits = maxExits;
        }
    }

    public static final class Result {
        public final Grid2D grid;
        public final BuildingGeometry geometry;
        public final String storeyName;
        public final double[] boundsM;
        public final double gridMinX;
        public final double gridMinY;
        /** exitId → cell 列表（已按实体 id 确定性排序）。 */
        public final Map<String, List<int[]>> exitCells;
        /** 可燃 cell 索引（升序）；FR-02 V1.0 口径 = 全部静态可通行 cell。 */
        public final int[] fuelCellIndices;
        public final List<String> warnings;

        Result(Grid2D grid, BuildingGeometry geometry, String storeyName, double[] boundsM,
               double gridMinX, double gridMinY, Map<String, List<int[]>> exitCells,
               int[] fuelCellIndices, List<String> warnings) {
            this.grid = grid;
            this.geometry = geometry;
            this.storeyName = storeyName;
            this.boundsM = boundsM;
            this.gridMinX = gridMinX;
            this.gridMinY = gridMinY;
            this.exitCells = Collections.unmodifiableMap(exitCells);
            this.fuelCellIndices = fuelCellIndices;
            this.warnings = Collections.unmodifiableList(warnings);
        }
    }

    public static Result extract(BuildingGeometry geometry, Options opt) throws BimException {
        if (geometry == null) {
            throw new BimException(IfcSubset.BIM_002, "BuildingGeometry is null");
        }
        if (opt.cellSizeM <= 0) {
            throw new BimException("CFG-008", "cellSizeM must be > 0");
        }
        String storeyName = opt.storeyName;
        if (storeyName == null) {
            storeyName = geometry.storeys().isEmpty() ? "" : geometry.storeys().get(0).name;
        }
        List<String> warnings = new ArrayList<String>();
        double[] b = geometry.boundsOf(storeyName);
        if (b == null || !Double.isFinite(b[0]) || !Double.isFinite(b[2])) {
            throw new BimException(IfcSubset.BIM_002,
                    "no usable 2D geometry for storey '" + storeyName + "'");
        }

        double widthM = b[2] - b[0];
        double heightM = b[3] - b[1];
        int nx = (int) Math.ceil(widthM / opt.cellSizeM) + 2 * MARGIN;
        int ny = (int) Math.ceil(heightM / opt.cellSizeM) + 2 * MARGIN;
        nx = Math.max(nx, 4);
        ny = Math.max(ny, 4);
        if (nx > opt.gridMaxX || ny > opt.gridMaxY) {
            throw new BimException(IfcSubset.BIM_003,
                    "derived grid " + nx + "x" + ny + " exceeds building.gridMax ["
                            + opt.gridMaxX + "," + opt.gridMaxY + "]");
        }
        if (nx > Grid2D.HARD_MAX_NX || ny > Grid2D.HARD_MAX_NY) {
            throw new BimException(IfcSubset.BIM_003,
                    "derived grid " + nx + "x" + ny + " exceeds hard limit 500x500");
        }
        long faces = geometry.wallsOf(storeyName).size() + geometry.doorsOf(storeyName).size()
                + geometry.slabsOf(storeyName).size();
        if (faces > (long) opt.gridMaxX * opt.gridMaxY) {
            throw new BimException(IfcSubset.BIM_003,
                    "geometry face count " + faces + " exceeds gridMax area "
                            + ((long) opt.gridMaxX * opt.gridMaxY));
        }

        double gridMinX = b[0] - opt.originX - MARGIN * opt.cellSizeM;
        double gridMinY = b[1] - opt.originY - MARGIN * opt.cellSizeM;
        Grid2D grid = new Grid2D(nx, ny);
        for (int iy = 0; iy < ny; iy++) {
            for (int ix = 0; ix < nx; ix++) {
                boolean border = (ix == 0 || iy == 0 || ix == nx - 1 || iy == ny - 1);
                grid.setCellType(ix, iy, border ? Grid2D.IMPASSABLE : Grid2D.FLOOR);
            }
        }

        Raster r = new Raster(grid, nx, ny, opt.cellSizeM, gridMinX, gridMinY);
        for (WallSegment w : geometry.wallsOf(storeyName)) {
            r.wall(w);
        }
        List<DoorCell> doorCells = new ArrayList<DoorCell>();
        for (DoorOpening d : geometry.doorsOf(storeyName)) {
            DoorCell dc = r.door(d);
            if (dc != null) {
                doorCells.add(dc);
            } else {
                warnings.add("door #" + d.entityId + " projects outside the derived grid; skipped");
            }
        }

        // 出口候选：靠近网格边界的门；一个都没有时取离楼层中心最远的门并记警告。
        List<DoorCell> candidates = new ArrayList<DoorCell>();
        double cx = (b[0] + b[2]) / 2 - opt.originX;
        double cy = (b[1] + b[3]) / 2 - opt.originY;
        for (DoorCell dc : doorCells) {
            int edge = Math.min(Math.min(dc.ix, dc.iy), Math.min(nx - 1 - dc.ix, ny - 1 - dc.iy));
            if (edge <= MARGIN + 2) {
                candidates.add(dc);
            }
        }
        if (candidates.isEmpty() && !doorCells.isEmpty()) {
            // V1.0 兜底：真实样例的门多为内门（无沿外墙的外门），取距楼层质心最远的
            // 若干门作为出口候选，保证至少一个可达出口且不把整层内门都当出口。
            final double fx = cx;
            final double fy = cy;
            Collections.sort(doorCells, new Comparator<DoorCell>() {
                @Override
                public int compare(DoorCell a, DoorCell b) {
                    int c = Double.compare(Math.hypot(b.worldX - fx, b.worldY - fy),
                            Math.hypot(a.worldX - fx, a.worldY - fy));
                    return c != 0 ? c : Long.compare(a.id, b.id);
                }
            });
            int promote = Math.min(Math.min(4, opt.maxExits), doorCells.size());
            for (int i = 0; i < promote; i++) {
                candidates.add(doorCells.get(i));
            }
            warnings.add("no perimeter door found; " + promote
                    + " farthest door(s) promoted to exit candidates (documented V1.0 heuristic)");
        }
        Collections.sort(candidates, new Comparator<DoorCell>() {
            @Override
            public int compare(DoorCell a, DoorCell b) {
                return Long.compare(a.id, b.id);
            }
        });
        int limit = Math.max(0, Math.min(opt.maxExits, candidates.size()));
        Map<String, List<int[]>> exits = new LinkedHashMap<String, List<int[]>>();
        for (int i = 0; i < limit; i++) {
            DoorCell dc = candidates.get(i);
            String id = String.format("bim-exit-%06d", dc.id);
            List<int[]> cells = new ArrayList<int[]>();
            cells.add(new int[]{dc.ix, dc.iy});
            exits.put(id, cells);
            grid.markExitCells(id, cells);
        }
        if (exits.isEmpty()) {
            warnings.add("no exit candidates derived from BIM; configure exits[] explicitly");
        }

        String bad = grid.firstInvalidExit();
        if (bad != null) {
            warnings.add("exit " + bad + " has no adjacent passable cell (CFG-013 candidate)");
        }

        int[] fuel = grid.passableCellIndices();
        return new Result(grid, geometry, storeyName, b, gridMinX, gridMinY,
                exits, fuel, warnings);
    }

    private static final class DoorCell {
        final long id;
        final int ix;
        final int iy;
        final double worldX;
        final double worldY;

        DoorCell(long id, int ix, int iy, double worldX, double worldY) {
            this.id = id;
            this.ix = ix;
            this.iy = iy;
            this.worldX = worldX;
            this.worldY = worldY;
        }
    }

    /** 世界米坐标 → cell；栅格化工具。 */
    private static final class Raster {
        private final Grid2D grid;
        private final int nx;
        private final int ny;
        private final double cell;
        private final double minX;
        private final double minY;

        Raster(Grid2D grid, int nx, int ny, double cell, double minX, double minY) {
            this.grid = grid;
            this.nx = nx;
            this.ny = ny;
            this.cell = cell;
            this.minX = minX;
            this.minY = minY;
        }

        int ix(double worldXM) {
            return (int) Math.floor((worldXM - minX) / cell);
        }

        int iy(double worldYM) {
            return (int) Math.floor((worldYM - minY) / cell);
        }

        private boolean inner(int x, int y) {
            return x > 0 && y > 0 && x < nx - 1 && y < ny - 1;
        }

        void wall(WallSegment w) {
            double len = Math.hypot(w.x2 - w.x1, w.y2 - w.y1);
            int steps = Math.max(1, (int) Math.ceil(len / (cell * 0.5)));
            int radius = Math.max(0, (int) Math.floor((w.thicknessM / 2.0) / cell));
            for (int s = 0; s <= steps; s++) {
                double t = (double) s / steps;
                int cx = ix(w.x1 + t * (w.x2 - w.x1));
                int cy = iy(w.y1 + t * (w.y2 - w.y1));
                for (int dy = -radius; dy <= radius; dy++) {
                    for (int dx = -radius; dx <= radius; dx++) {
                        int x = cx + dx;
                        int y = cy + dy;
                        if (inner(x, y)) {
                            grid.setCellType(x, y, Grid2D.IMPASSABLE);
                        }
                    }
                }
            }
        }

        /** 清除门洞周围的墙 cell，中心标 DOOR；返回 cell（越界返回 null）。 */
        DoorCell door(DoorOpening d) {
            int cx = ix(d.x);
            int cy = iy(d.y);
            if (!inner(cx, cy)) {
                return null;
            }
            int radius = Math.max(1, (int) Math.ceil(d.widthM / (2.0 * cell)));
            for (int dy = -radius; dy <= radius; dy++) {
                for (int dx = -radius; dx <= radius; dx++) {
                    int x = cx + dx;
                    int y = cy + dy;
                    if (!inner(x, y)) {
                        continue;
                    }
                    grid.setCellType(x, y, (dx == 0 && dy == 0) ? Grid2D.DOOR : Grid2D.FLOOR);
                    grid.clearExitAt(grid.index(x, y));
                }
            }
            return new DoorCell(d.entityId, cx, cy, d.x, d.y);
        }
    }
}
