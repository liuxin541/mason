package com.masonfire.bim;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * {@code ifc-subset-v1} 语义映射（B2）：把 {@link SpfModel} 的值树解释为
 * {@link BuildingGeometry}。规则见 docs/spec/ifc-subset-v1.md §3/§4。
 *
 * <p>纯 Java 8、零新增依赖、不 import legacy。设计要点：
 * <ul>
 *   <li>单位不可推导 → BIM-002，不猜测换算；</li>
 *   <li>放置链父子递归求世界坐标（平移 + Z 轴旋转）；</li>
 *   <li>墙段走 {@code Axis/Curve2D} 中心线主路径（实测样例 115/115 覆盖），
 *       Brep 只做外环尽力提取；</li>
 *   <li>无法识别的几何跳过 + 警告，绝不阻断导入；</li>
 *   <li>3D 几何表只写入 {@code solids()}，不参与任何仿真状态。</li>
 * </ul>
 */
public final class IfcSubsetImporter {

    // ---- IFC 参数位置（0-based，IFC2X3） ----
    private static final int P_PROJECT_UNITS = 8;
    private static final int P_STOREY_NAME = 2;
    private static final int P_STOREY_PLACEMENT = 5;
    private static final int P_STOREY_ELEVATION = 9;
    private static final int P_PRODUCT_PLACEMENT = 5;
    private static final int P_PRODUCT_SHAPE = 6;
    // IFC2X3 IfcDoor: 参数 8 = OverallHeight，参数 9 = OverallWidth（顺序与直觉相反）
    private static final int P_DOOR_HEIGHT = 8;
    private static final int P_DOOR_WIDTH = 9;
    private static final int P_SHAPE_REPS = 2;
    private static final int P_REP_IDENTIFIER = 1;
    private static final int P_REP_ITEMS = 3;
    private static final int P_EXTRUDED_PROFILE = 0;
    private static final int P_EXTRUDED_POSITION = 1;
    private static final int P_EXTRUDED_DEPTH = 3;
    private static final int P_RECT_PROFILE_POSITION = 2;
    private static final int P_RECT_XDIM = 3;
    private static final int P_RECT_YDIM = 4;
    private static final int P_ARB_PROFILE_CURVE = 2;
    private static final int P_MAP_ITEM_MAP = 0;
    private static final int P_MAP_SHAPE_REP = 1;

    private static final double DEFAULT_WALL_THICKNESS_M = 0.25;
    private static final double DEFAULT_WALL_HEIGHT_M = 3.0;
    private static final double DEFAULT_DOOR_WIDTH_M = 0.9;
    private static final double DEFAULT_DOOR_HEIGHT_M = 2.1;

    private final SpfModel model;
    private final String inputHash;
    private final Set<String> warningSet = new LinkedHashSet<String>();
    private final List<String> warnings = new ArrayList<String>();
    private UnitContext unit;
    private List<Storey> storeys = new ArrayList<Storey>();

    public IfcSubsetImporter(SpfModel model, String inputHash) {
        this.model = model;
        this.inputHash = inputHash;
    }

    public BuildingGeometry build() throws BimException {
        if (model == null || model.retainedEntityCount() == 0) {
            throw new BimException(IfcSubset.BIM_001, "no supported IFC entities in DATA section");
        }
        for (String w : model.warnings()) {
            warn(w);
        }
        unit = resolveUnits();
        storeys = readStoreys();

        List<WallSegment> walls = new ArrayList<WallSegment>();
        List<DoorOpening> doors = new ArrayList<DoorOpening>();
        List<Slab> slabs = new ArrayList<Slab>();
        List<Solid3D> solids = new ArrayList<Solid3D>();

        for (SpfEntity e : model.entities().values()) {
            String type = e.type();
            if ("IFCWALL".equals(type) || "IFCWALLSTANDARDCASE".equals(type)) {
                readWall(e, walls, solids);
            } else if ("IFCDOOR".equals(type)) {
                readDoor(e, doors, solids);
            } else if ("IFCSLAB".equals(type)) {
                readSlab(e, slabs, solids);
            }
        }
        if (walls.isEmpty() && slabs.isEmpty()) {
            warn("no wall/slab geometry recognised; 2D extraction will fail");
        }
        return new BuildingGeometry(model.schema(), inputHash, unit,
                storeys, walls, doors, slabs, solids, warnings);
    }

    // ------------------------------------------------------------------ 单位

    private UnitContext resolveUnits() throws BimException {
        SpfEntity project = firstOfType("IFCPROJECT");
        long assignmentRef = 0;
        if (project != null) {
            SpfValue v = project.param(P_PROJECT_UNITS);
            if (v.isReference() && isType(v.reference(), "IFCUNITASSIGNMENT")) {
                assignmentRef = v.reference();
            }
            if (assignmentRef == 0) {
                for (SpfValue p : project.params()) {
                    if (p.isReference() && isType(p.reference(), "IFCUNITASSIGNMENT")) {
                        assignmentRef = p.reference();
                        break;
                    }
                }
            }
        }
        if (assignmentRef == 0) {
            // 有些导出器不写 IFCPROJECT 的 UnitsInContext：直接在全模型里找唯一 assignment
            for (SpfEntity e : model.entities().values()) {
                if ("IFCUNITASSIGNMENT".equals(e.type())) {
                    assignmentRef = e.id();
                    break;
                }
            }
        }
        if (assignmentRef == 0) {
            throw new BimException(IfcSubset.BIM_002,
                    "IFCUNITASSIGNMENT / .LENGTHUNIT. missing; cannot derive metres");
        }
        SpfEntity assignment = entity(assignmentRef);
        if (assignment == null) {
            throw new BimException(IfcSubset.BIM_002, "IFCUNITASSIGNMENT #" + assignmentRef + " not retained");
        }
        for (long u : referenceList(assignment.param(0))) {
            SpfEntity ue = entity(u);
            if (ue == null || !isLengthUnit(ue)) {
                continue;
            }
            double factor = lengthFactor(ue, new HashSet<Long>());
            if (Double.isFinite(factor) && factor > 0.0) {
                return new UnitContext(factor, ue.id(), describeUnit(ue));
            }
            throw new BimException(IfcSubset.BIM_002,
                    "length unit #" + ue.id() + " ('" + describeUnit(ue) + "') is not convertible to metres");
        }
        throw new BimException(IfcSubset.BIM_002, "no .LENGTHUNIT. in IFCUNITASSIGNMENT");
    }

    private boolean isLengthUnit(SpfEntity e) {
        int typeIndex = "IFCSIUNIT".equals(e.type()) ? 1
                : "IFCCONVERSIONBASEDUNIT".equals(e.type()) ? 1 : -1;
        return typeIndex >= 0 && "LENGTHUNIT".equals(enumOrText(e.param(typeIndex)));
    }

    private double lengthFactor(SpfEntity e, Set<Long> visiting) {
        if (e == null || !visiting.add(e.id())) {
            return Double.NaN;
        }
        double result = Double.NaN;
        if ("IFCSIUNIT".equals(e.type())) {
            String name = enumOrText(e.param(3));
            if (!"METRE".equals(name)) {
                warn("unsupported SI length unit name: " + name + " (#" + e.id() + ")");
            } else {
                result = siPrefix(enumOrText(e.param(2)));
            }
        } else if ("IFCCONVERSIONBASEDUNIT".equals(e.type())) {
            long measureRef = ref(e.param(3));
            SpfEntity measure = entity(measureRef);
            if (measure != null && "IFCMEASUREWITHUNIT".equals(measure.type())) {
                SpfValue typed = measure.param(0);
                double value = typed.isList() && typed.size() > 0
                        ? typed.item(0).asDouble() : Double.NaN;
                double base = lengthFactor(entity(ref(measure.param(1))), visiting);
                if (Double.isFinite(value) && Double.isFinite(base)) {
                    result = value * base;
                }
            }
        }
        visiting.remove(e.id());
        return result;
    }

    private static double siPrefix(String prefix) {
        if (prefix == null || prefix.isEmpty() || "$".equals(prefix) || "NONE".equals(prefix)) {
            return 1.0;
        }
        if ("MILLI".equals(prefix)) return 1e-3;
        if ("CENTI".equals(prefix)) return 1e-2;
        if ("DECI".equals(prefix)) return 1e-1;
        if ("DECA".equals(prefix)) return 1e1;
        if ("HECTO".equals(prefix)) return 1e2;
        if ("KILO".equals(prefix)) return 1e3;
        if ("MEGA".equals(prefix)) return 1e6;
        return Double.NaN;
    }

    private String describeUnit(SpfEntity e) {
        if ("IFCSIUNIT".equals(e.type())) {
            return "IFCSIUNIT(" + enumOrText(e.param(2)) + "," + enumOrText(e.param(3)) + ")";
        }
        return e.type() + " #" + e.id();
    }

    // ------------------------------------------------------------------ 楼层

    private List<Storey> readStoreys() {
        List<Storey> out = new ArrayList<Storey>();
        for (SpfEntity e : model.entities().values()) {
            if (!"IFCBUILDINGSTOREY".equals(e.type())) {
                continue;
            }
            String name = e.param(P_STOREY_NAME).asString();
            if (name == null || name.isEmpty()) {
                name = "STOREY-" + e.id();
            }
            double elevation = e.param(P_STOREY_ELEVATION).asDouble();
            if (!Double.isFinite(elevation)) {
                warn("storey #" + e.id() + " has no numeric elevation; using 0");
                elevation = 0.0;
            }
            out.add(new Storey(e.id(), name, unit.toMeters(elevation),
                    ref(e.param(P_STOREY_PLACEMENT)), 0));
        }
        java.util.Collections.sort(out, new Comparator<Storey>() {
            @Override
            public int compare(Storey a, Storey b) {
                int c = Double.compare(a.elevationM, b.elevationM);
                return c != 0 ? c : Long.compare(a.entityId, b.entityId);
            }
        });
        List<Storey> indexed = new ArrayList<Storey>();
        for (int i = 0; i < out.size(); i++) {
            Storey s = out.get(i);
            indexed.add(new Storey(s.entityId, s.name, s.elevationM, s.placementRef, i));
        }
        if (indexed.isEmpty()) {
            warn("no IFCBUILDINGSTOREY found; using synthetic storey 0F");
            indexed.add(new Storey(0, "0F", 0.0, 0, 0));
        }
        return indexed;
    }

    /** 由构件放置链的祖先判定楼层；找不到时按标高兜底并记警告。 */
    private String storeyOf(long placementRef) {
        long cur = placementRef;
        Set<Long> visited = new HashSet<Long>();
        while (cur > 0 && visited.add(cur)) {
            for (Storey s : storeys) {
                if (s.placementRef == cur) {
                    return s.name;
                }
            }
            SpfEntity e = entity(cur);
            if (e == null || !"IFCLOCALPLACEMENT".equals(e.type())) {
                break;
            }
            cur = ref(e.param(0));
        }
        Placement p = placementOf(placementRef);
        Storey best = null;
        for (Storey s : storeys) {
            if (s.elevationM <= p.z + 1e-6 && (best == null || s.elevationM > best.elevationM)) {
                best = s;
            }
        }
        if (best == null) {
            best = storeys.get(0);
        }
        warn("storey of placement #" + placementRef + " inferred from elevation: " + best.name);
        return best.name;
    }

    // ------------------------------------------------------------------ 放置链

    private Placement placementOf(long id) {
        return placementOf(id, new HashSet<Long>());
    }

    private Placement placementOf(long id, Set<Long> visiting) {
        if (id <= 0 || !visiting.add(id)) {
            return Placement.IDENTITY;
        }
        SpfEntity e = entity(id);
        Placement result;
        if (e == null) {
            warn("placement #" + id + " not retained in whitelist");
            result = Placement.IDENTITY;
        } else if ("IFCLOCALPLACEMENT".equals(e.type())) {
            Placement parent = placementOf(ref(e.param(0)), visiting);
            Placement local = axisPlacement(ref(e.param(1)));
            result = parent.compose(local);
        } else if ("IFCAXIS2PLACEMENT3D".equals(e.type())
                || "IFCAXIS2PLACEMENT2D".equals(e.type())) {
            result = axisPlacement(id);
        } else {
            result = Placement.IDENTITY;
        }
        visiting.remove(id);
        return result;
    }

    /** 世界放置：平移量已换算为米。 */
    private Placement axisPlacement(long id) {
        Placement raw = rawAxisPlacement(id);
        return new Placement(unit.toMeters(raw.x), unit.toMeters(raw.y),
                unit.toMeters(raw.z), raw.cos, raw.sin);
    }

    /** 剖面局部放置：平移量仍是模型单位，用于与同为模型单位的轮廓点组合。 */
    private Placement rawAxisPlacement(long id) {
        if (id <= 0) {
            return Placement.IDENTITY;
        }
        SpfEntity e = entity(id);
        if (e == null) {
            return Placement.IDENTITY;
        }
        boolean is2d = "IFCAXIS2PLACEMENT2D".equals(e.type());
        double[] p = cartesian(ref(e.param(0)));
        long dirRef = is2d ? ref(e.param(1)) : ref(e.param(2));
        double[] dir = direction(dirRef);
        if (!is2d) {
            double[] axis = direction(ref(e.param(1)));
            if (axis != null && Math.abs(axis[2]) < 0.999) {
                warn("non-Z axis placement #" + id + "; treated as identity rotation");
            }
        }
        double angle = (dir != null && Math.hypot(dir[0], dir[1]) > 1e-9)
                ? Math.atan2(dir[1], dir[0]) : 0.0;
        return Placement.fromAngle(p[0], p[1], p[2], angle);
    }

    /** IFCCARTESIANPOINT 的坐标（模型单位）。 */
    private double[] cartesian(long id) {
        SpfEntity e = entity(id);
        double[] out = {0, 0, 0};
        if (e == null || !"IFCCARTESIANPOINT".equals(e.type())) {
            return out;
        }
        SpfValue list = e.param(0);
        for (int i = 0; i < Math.min(3, list.size()); i++) {
            double v = list.item(i).asDouble();
            out[i] = Double.isFinite(v) ? v : 0.0;
        }
        return out;
    }

    private double[] direction(long id) {
        SpfEntity e = entity(id);
        if (e == null || !"IFCDIRECTION".equals(e.type())) {
            return null;
        }
        double[] out = {0, 0, 0};
        SpfValue list = e.param(0);
        for (int i = 0; i < Math.min(3, list.size()); i++) {
            double v = list.item(i).asDouble();
            out[i] = Double.isFinite(v) ? v : 0.0;
        }
        return out;
    }

    /** 把模型单位的局部 XY 点变换为世界米坐标扁平数组。 */
    private double[] transform(double[] flatModelUnits, Placement p) {
        double[] out = new double[flatModelUnits.length];
        for (int i = 0; i + 1 < flatModelUnits.length; i += 2) {
            double[] w = p.apply(unit.toMeters(flatModelUnits[i]),
                    unit.toMeters(flatModelUnits[i + 1]), 0.0);
            out[i] = w[0];
            out[i + 1] = w[1];
        }
        return out;
    }

    // ------------------------------------------------------------------ 构件

    private void readWall(SpfEntity e, List<WallSegment> walls, List<Solid3D> solids) {
        long placementRef = ref(e.param(P_PRODUCT_PLACEMENT));
        long shapeRef = ref(e.param(P_PRODUCT_SHAPE));
        Placement w = placementOf(placementRef);
        String storey = storeyOf(placementRef);

        List<SpfEntity> extrusions = new ArrayList<SpfEntity>();
        collectExtrusions(shapeRef, extrusions, new HashSet<Long>(), 0);
        double thickness = DEFAULT_WALL_THICKNESS_M;
        double height = DEFAULT_WALL_HEIGHT_M;
        boolean thicknessFound = false;
        boolean heightFound = false;
        for (SpfEntity solid : extrusions) {
            double yDim = rectangleYDim(solid);
            if (Double.isFinite(yDim) && yDim > 0 && (!thicknessFound || yDim < thickness)) {
                thickness = yDim;
                thicknessFound = true;
            }
            double d = unit.toMeters(solid.param(P_EXTRUDED_DEPTH).asDouble());
            if (Double.isFinite(d) && d > 0 && (!heightFound || d > height)) {
                height = d;
                heightFound = true;
            }
        }
        if (!thicknessFound) {
            warn("wall #" + e.id() + " has no rectangle profile; thickness defaults to 0.25 m");
        }

        int before = solids.size();
        addSolidsFromExtrusions(extrusions, w, storey, "wall", solids);

        List<double[]> axisPolylines = axisPolylines(shapeRef);
        if (axisPolylines.isEmpty()) {
            // Brep / 任意轮廓降级：取外环包围盒主轴
            double[] poly = firstPolygon(shapeRef, w);
            if (poly != null && poly.length >= 8) {
                double[] b = bounds(poly);
                if (b[2] - b[0] >= b[3] - b[1]) {
                    walls.add(segment(e.id(), storey, b[0], (b[1] + b[3]) / 2,
                            b[2], (b[1] + b[3]) / 2, thickness, height, w.z));
                } else {
                    walls.add(segment(e.id(), storey, (b[0] + b[2]) / 2, b[1],
                            (b[0] + b[2]) / 2, b[3], thickness, height, w.z));
                }
                warn("wall #" + e.id() + " has no Axis curve; projected from Brep outer bound");
            } else {
                warn("wall #" + e.id() + " geometry unrecognised; skipped");
            }
        } else {
            for (double[] poly : axisPolylines) {
                double[] world = transform(poly, w);
                for (int i = 0; i + 3 < world.length; i += 2) {
                    if (Math.hypot(world[i + 2] - world[i], world[i + 3] - world[i + 1]) < 1e-9) {
                        continue;
                    }
                    walls.add(segment(e.id(), storey, world[i], world[i + 1],
                            world[i + 2], world[i + 3], thickness, height, w.z));
                }
            }
        }
        if (solids.size() == before) {
            solids.add(boxAt(w, storey, "wall", thickness, height, 0.0));
        }
    }

    private WallSegment segment(long id, String storey, double x1, double y1,
                                double x2, double y2, double thickness, double height, double z) {
        return new WallSegment(id, storey, x1, y1, x2, y2, thickness, height, z);
    }

    private void readDoor(SpfEntity e, List<DoorOpening> doors, List<Solid3D> solids) {
        long placementRef = ref(e.param(P_PRODUCT_PLACEMENT));
        Placement p = placementOf(placementRef);
        String storey = storeyOf(placementRef);
        double width = unit.toMeters(e.param(P_DOOR_WIDTH).asDouble());
        double height = unit.toMeters(e.param(P_DOOR_HEIGHT).asDouble());
        if (!Double.isFinite(width) || width <= 0) {
            width = DEFAULT_DOOR_WIDTH_M;
            warn("door #" + e.id() + " width missing; defaults to 0.9 m");
        }
        if (!Double.isFinite(height) || height <= 0) {
            height = DEFAULT_DOOR_HEIGHT_M;
            warn("door #" + e.id() + " height missing; defaults to 2.1 m");
        }
        doors.add(new DoorOpening(e.id(), storey, p.x, p.y, p.z, width, height));
        solids.add(boxAt(p, storey, "door", width, height, p.z));
    }

    private void readSlab(SpfEntity e, List<Slab> slabs, List<Solid3D> solids) {
        long placementRef = ref(e.param(P_PRODUCT_PLACEMENT));
        long shapeRef = ref(e.param(P_PRODUCT_SHAPE));
        Placement p = placementOf(placementRef);
        String storey = storeyOf(placementRef);
        double[] poly = firstPolygon(shapeRef, p);
        double thickness = 0.2;
        double height = 0.2;
        List<SpfEntity> extrusions = new ArrayList<SpfEntity>();
        collectExtrusions(shapeRef, extrusions, new HashSet<Long>(), 0);
        for (SpfEntity solid : extrusions) {
            double d = unit.toMeters(solid.param(P_EXTRUDED_DEPTH).asDouble());
            if (Double.isFinite(d) && d > 0) {
                thickness = d;
                height = d;
                break;
            }
        }
        if (poly == null || poly.length < 6) {
            warn("slab #" + e.id() + " outline unrecognised; skipped");
            return;
        }
        slabs.add(new Slab(e.id(), storey, poly, p.z, thickness));
        solids.add(new Solid3D("slab", storey, poly, p.z, height));
    }

    // ------------------------------------------------------------------ 几何遍历

    /** 收集 Body 中全部 IFCEXTRUDEDAREASOLID（穿透 MappedItem / RepresentationMap）。 */
    private void collectExtrusions(long refId, List<SpfEntity> out, Set<Long> seen, int depth) {
        if (refId <= 0 || depth > 12 || !seen.add(refId)) {
            return;
        }
        SpfEntity e = entity(refId);
        if (e == null) {
            return;
        }
        String t = e.type();
        if ("IFCEXTRUDEDAREASOLID".equals(t)) {
            out.add(e);
            return;
        }
        if ("IFCPRODUCTDEFINITIONSHAPE".equals(t)) {
            for (long r : referenceList(e.param(P_SHAPE_REPS))) {
                collectExtrusions(r, out, seen, depth + 1);
            }
        } else if ("IFCSHAPEREPRESENTATION".equals(t)) {
            for (long r : referenceList(e.param(P_REP_ITEMS))) {
                collectExtrusions(r, out, seen, depth + 1);
            }
        } else if ("IFCMAPPEDITEM".equals(t)) {
            collectExtrusions(ref(e.param(P_MAP_ITEM_MAP)), out, seen, depth + 1);
        } else if ("IFCREPRESENTATIONMAP".equals(t)) {
            collectExtrusions(ref(e.param(P_MAP_SHAPE_REP)), out, seen, depth + 1);
        }
    }

    /** 找产品形状中标识为 'Axis' 的表示里的所有 IFC POLYLINE 点列（模型单位，局部坐标）。 */
    private List<double[]> axisPolylines(long shapeRef) {
        List<double[]> out = new ArrayList<double[]>();
        SpfEntity shape = entity(shapeRef);
        if (shape == null) {
            return out;
        }
        List<SpfEntity> reps = new ArrayList<SpfEntity>();
        if ("IFCPRODUCTDEFINITIONSHAPE".equals(shape.type())) {
            for (long r : referenceList(shape.param(P_SHAPE_REPS))) {
                SpfEntity rep = entity(r);
                if (rep != null && "IFCSHAPEREPRESENTATION".equals(rep.type())) {
                    reps.add(rep);
                }
            }
        } else if ("IFCSHAPEREPRESENTATION".equals(shape.type())) {
            reps.add(shape);
        }
        for (SpfEntity rep : reps) {
            if (!"Axis".equalsIgnoreCase(rep.param(P_REP_IDENTIFIER).asString())) {
                continue;
            }
            for (long itemRef : referenceList(rep.param(P_REP_ITEMS))) {
                double[] poly = polylinePoints(itemRef);
                if (poly != null && poly.length >= 4) {
                    out.add(poly);
                }
            }
        }
        return out;
    }

    /** 沿形状链尽力提取第一份外环轮廓，返回世界米坐标扁平数组；失败返回 null。 */
    private double[] firstPolygon(long shapeRef, Placement productPlacement) {
        double[] poly = findPolygonRecursive(shapeRef, new HashSet<Long>(), 0);
        return poly == null ? null : transform(poly, productPlacement);
    }

    private double[] findPolygonRecursive(long refId, Set<Long> seen, int depth) {
        if (refId <= 0 || depth > 12 || !seen.add(refId)) {
            return null;
        }
        SpfEntity e = entity(refId);
        if (e == null) {
            return null;
        }
        String t = e.type();
        if ("IFCPOLYLINE".equals(t) || "IFCPOLYLOOP".equals(t)) {
            return polylinePoints(refId);
        }
        if ("IFCARBITRARYCLOSEDPROFILEDEF".equals(t)
                || "IFCARBITRARYPROFILEDEFWITHVOIDS".equals(t)) {
            return findPolygonRecursive(ref(e.param(P_ARB_PROFILE_CURVE)), seen, depth + 1);
        }
        if ("IFCRECTANGLEPROFILEDEF".equals(t)) {
            return rectanglePolygon(refId);
        }
        if ("IFCEXTRUDEDAREASOLID".equals(t)) {
            return findPolygonRecursive(ref(e.param(P_EXTRUDED_PROFILE)), seen, depth + 1);
        }
        if ("IFCPRODUCTDEFINITIONSHAPE".equals(t)) {
            return firstOf(referenceList(e.param(P_SHAPE_REPS)), seen, depth + 1);
        }
        if ("IFCSHAPEREPRESENTATION".equals(t)) {
            return firstOf(referenceList(e.param(P_REP_ITEMS)), seen, depth + 1);
        }
        if ("IFCMAPPEDITEM".equals(t)) {
            return findPolygonRecursive(ref(e.param(P_MAP_ITEM_MAP)), seen, depth + 1);
        }
        if ("IFCREPRESENTATIONMAP".equals(t)) {
            return findPolygonRecursive(ref(e.param(P_MAP_SHAPE_REP)), seen, depth + 1);
        }
        if ("IFCFACETEDBREP".equals(t) || "IFCCLOSEDSHELL".equals(t)
                || "IFCFACE".equals(t) || "IFCFACEOUTERBOUND".equals(t)) {
            return firstOf(referenceList(e.param(0)), seen, depth + 1);
        }
        return null;
    }

    private double[] firstOf(List<Long> refs, Set<Long> seen, int depth) {
        for (long r : refs) {
            double[] poly = findPolygonRecursive(r, seen, depth);
            if (poly != null && poly.length >= 6) {
                return poly;
            }
        }
        return null;
    }

    private double[] polylinePoints(long refId) {
        SpfEntity e = entity(refId);
        if (e == null || !("IFCPOLYLINE".equals(e.type()) || "IFCPOLYLOOP".equals(e.type()))) {
            return null;
        }
        List<Long> pts = referenceList(e.param(0));
        if (pts.size() < 2) {
            return null;
        }
        double[] out = new double[pts.size() * 2];
        for (int i = 0; i < pts.size(); i++) {
            double[] c = cartesian(pts.get(i));
            out[2 * i] = c[0];
            out[2 * i + 1] = c[1];
        }
        return out;
    }

    /** IFCRECTANGLEPROFILEDEF 的四角（剖面局部坐标，模型单位，已含 2D 放置旋转）。 */
    private double[] rectanglePolygon(long refId) {
        SpfEntity e = entity(refId);
        if (e == null || !"IFCRECTANGLEPROFILEDEF".equals(e.type())) {
            return null;
        }
        // 返回模型单位坐标，与 polylinePoints 一致；由 transform() 统一换算到米。
        double xDim = e.param(P_RECT_XDIM).asDouble();
        double yDim = e.param(P_RECT_YDIM).asDouble();
        if (!Double.isFinite(xDim) || !Double.isFinite(yDim) || xDim <= 0 || yDim <= 0) {
            return null;
        }
        Placement pos = rawAxisPlacement(ref(e.param(P_RECT_PROFILE_POSITION)));
        double[][] corners = {
                {-xDim / 2, -yDim / 2}, {xDim / 2, -yDim / 2},
                {xDim / 2, yDim / 2}, {-xDim / 2, yDim / 2}};
        double[] out = new double[8];
        for (int i = 0; i < 4; i++) {
            double[] w = pos.apply(corners[i][0], corners[i][1], 0.0);
            out[2 * i] = w[0];
            out[2 * i + 1] = w[1];
        }
        return out;
    }

    private double rectangleYDim(SpfEntity solid) {
        SpfEntity profile = entity(ref(solid.param(P_EXTRUDED_PROFILE)));
        if (profile == null || !"IFCRECTANGLEPROFILEDEF".equals(profile.type())) {
            return Double.NaN;
        }
        double v = unit.toMeters(profile.param(P_RECT_YDIM).asDouble());
        return Double.isFinite(v) && v > 0 ? v : Double.NaN;
    }

    private void addSolidsFromExtrusions(List<SpfEntity> extrusions, Placement product,
                                         String storey, String kind, List<Solid3D> out) {
        for (SpfEntity solid : extrusions) {
            double[] local = findPolygonRecursive(ref(solid.param(P_EXTRUDED_PROFILE)),
                    new HashSet<Long>(), 0);
            if (local == null || local.length < 6) {
                continue;
            }
            Placement solidPos = axisPlacement(ref(solid.param(P_EXTRUDED_POSITION)));
            Placement combined = product.compose(solidPos);
            double depth = unit.toMeters(solid.param(P_EXTRUDED_DEPTH).asDouble());
            if (!Double.isFinite(depth) || depth <= 0) {
                depth = DEFAULT_WALL_HEIGHT_M;
            }
            out.add(new Solid3D(kind, storey, transform(local, combined), combined.z, depth));
        }
    }

    /** 无可用挤出体时的兜底：以构件放置点为中心的小方盒（仅 3D 展示）。 */
    private Solid3D boxAt(Placement p, String storey, String kind,
                          double widthM, double heightM, double baseZ) {
        double h = widthM / 2;
        double[] points = {-h, -h, h, -h, h, h, -h, h};
        double[] world = new double[8];
        for (int i = 0; i < 8; i += 2) {
            double[] w = p.apply(points[i], points[i + 1], 0.0);
            world[i] = w[0];
            world[i + 1] = w[1];
        }
        return new Solid3D(kind, storey, world, baseZ, heightM);
    }

    private static double[] bounds(double[] flat) {
        double minX = Double.POSITIVE_INFINITY;
        double minY = Double.POSITIVE_INFINITY;
        double maxX = Double.NEGATIVE_INFINITY;
        double maxY = Double.NEGATIVE_INFINITY;
        for (int i = 0; i + 1 < flat.length; i += 2) {
            minX = Math.min(minX, flat[i]);
            maxX = Math.max(maxX, flat[i]);
            minY = Math.min(minY, flat[i + 1]);
            maxY = Math.max(maxY, flat[i + 1]);
        }
        return new double[]{minX, minY, maxX, maxY};
    }

    // ------------------------------------------------------------------ 小工具

    private SpfEntity entity(long id) {
        return id <= 0 ? null : model.entity(id);
    }

    private boolean isType(long id, String type) {
        SpfEntity e = entity(id);
        return e != null && type.equals(e.type());
    }

    private SpfEntity firstOfType(String type) {
        for (SpfEntity e : model.entities().values()) {
            if (type.equals(e.type())) {
                return e;
            }
        }
        return null;
    }

    private static long ref(SpfValue v) {
        return v != null && v.isReference() ? v.reference() : 0L;
    }

    private static List<Long> referenceList(SpfValue v) {
        List<Long> out = new ArrayList<Long>();
        if (v == null || !v.isList()) {
            return out;
        }
        for (SpfValue item : v.items()) {
            if (item.isReference()) {
                out.add(item.reference());
            }
        }
        return out;
    }

    private static String enumOrText(SpfValue v) {
        if (v == null || v.isNull()) {
            return "";
        }
        String s = v.asString();
        return s == null ? "" : s;
    }

    private void warn(String message) {
        if (warningSet.add(message) && warnings.size() < 200) {
            warnings.add(message);
        }
    }
}
