package com.masonfire.bim;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * BIM 语义映射产物（B2）：不可变快照。
 *
 * <p>包含单层 2D 仿真所需的全部几何（楼层、墙段、门、楼板轮廓），以及
 * <b>仅供可视化</b>的 {@link Solid3D} 表。{@link PlanExtractor} 只消费 2D 部分，
 * 因此 {@link #without3D()} 可用于降级 / 回归对照而不会改变网格（docs/spec/ifc-subset-v1.md §7）。
 */
public final class BuildingGeometry implements com.masonfire.spi.SceneGeometry {

    private final String schema;
    private final String inputHash;
    private final UnitContext unit;
    private final List<Storey> storeys;
    private final List<WallSegment> walls;
    private final List<DoorOpening> doors;
    private final List<Slab> slabs;
    private final List<Solid3D> solids;
    private final List<String> warnings;

    public BuildingGeometry(String schema, String inputHash, UnitContext unit,
                            List<Storey> storeys, List<WallSegment> walls,
                            List<DoorOpening> doors, List<Slab> slabs,
                            List<Solid3D> solids, List<String> warnings) {
        this.schema = schema;
        this.inputHash = inputHash;
        this.unit = unit;
        this.storeys = immutable(storeys);
        this.walls = immutable(walls);
        this.doors = immutable(doors);
        this.slabs = immutable(slabs);
        this.solids = immutable(solids);
        this.warnings = immutable(warnings);
    }

    private static <T> List<T> immutable(List<T> src) {
        return Collections.unmodifiableList(new ArrayList<T>(src == null
                ? Collections.<T>emptyList() : src));
    }

    public String schema() {
        return schema;
    }

    public String inputHash() {
        return inputHash;
    }

    public UnitContext unit() {
        return unit;
    }

    public List<Storey> storeys() {
        return storeys;
    }

    public List<WallSegment> walls() {
        return walls;
    }

    public List<DoorOpening> doors() {
        return doors;
    }

    public List<Slab> slabs() {
        return slabs;
    }

    /** 3D 几何表；降级时为空列表。 */
    public List<Solid3D> solids() {
        return solids;
    }

    public List<String> warnings() {
        return warnings;
    }

    public boolean has3D() {
        return !solids.isEmpty();
    }

    /** 剥离 3D 表，用于降级路径与「3D 不影响仿真」对照。2D 部分逐字段不变。 */
    public BuildingGeometry without3D() {
        return new BuildingGeometry(schema, inputHash, unit, storeys, walls, doors, slabs,
                Collections.<Solid3D>emptyList(), warnings);
    }

    /** 按名称或 0-based 序号选层；找不到返回 null。 */
    public Storey storey(String nameOrIndex) {
        if (nameOrIndex == null || nameOrIndex.isEmpty()) {
            return storeys.isEmpty() ? null : storeys.get(0);
        }
        for (Storey s : storeys) {
            if (nameOrIndex.equals(s.name) || nameOrIndex.equals(String.valueOf(s.index))) {
                return s;
            }
        }
        return null;
    }

    public List<WallSegment> wallsOf(String storeyName) {
        return filterStorey(walls, storeyName);
    }

    public List<DoorOpening> doorsOf(String storeyName) {
        return filterStorey(doors, storeyName);
    }

    public List<Slab> slabsOf(String storeyName) {
        return filterStorey(slabs, storeyName);
    }

    private static <T> List<T> filterStorey(List<T> src, String storeyName) {
        List<T> out = new ArrayList<T>();
        for (T t : src) {
            String s = null;
            if (t instanceof WallSegment) {
                s = ((WallSegment) t).storey;
            } else if (t instanceof DoorOpening) {
                s = ((DoorOpening) t).storey;
            } else if (t instanceof Slab) {
                s = ((Slab) t).storey;
            }
            if (storeyName == null || storeyName.equals(s)) {
                out.add(t);
            }
        }
        return out;
    }

    /**
     * 目标楼层 2D 包围盒 {@code [minX,minY,maxX,maxY]}（米）；
     * 汇总墙段端点与楼板轮廓，无几何时返回 null。
     */
    public double[] boundsOf(String storeyName) {
        double minX = Double.POSITIVE_INFINITY;
        double minY = Double.POSITIVE_INFINITY;
        double maxX = Double.NEGATIVE_INFINITY;
        double maxY = Double.NEGATIVE_INFINITY;
        for (WallSegment w : wallsOf(storeyName)) {
            minX = Math.min(minX, Math.min(w.x1, w.x2));
            maxX = Math.max(maxX, Math.max(w.x1, w.x2));
            minY = Math.min(minY, Math.min(w.y1, w.y2));
            maxY = Math.max(maxY, Math.max(w.y1, w.y2));
        }
        for (Slab s : slabsOf(storeyName)) {
            double[] p = s.polygonXY;
            for (int i = 0; i + 1 < p.length; i += 2) {
                minX = Math.min(minX, p[i]);
                maxX = Math.max(maxX, p[i]);
                minY = Math.min(minY, p[i + 1]);
                maxY = Math.max(maxY, p[i + 1]);
            }
        }
        if (!Double.isFinite(minX)) {
            return null;
        }
        return new double[]{minX, minY, maxX, maxY};
    }
}
