package com.masonfire.bim;

/**
 * 墙段（B2）：由 {@code Axis/Curve2D} 的 IFC POLYLINE 相邻点两两生成，
 * 端点已沿放置链变换为世界米坐标。V1.0 只把 XY 投影用于 2D 栅格化。
 */
public final class WallSegment {

    public final long entityId;
    public final String storey;
    public final double x1;
    public final double y1;
    public final double x2;
    public final double y2;
    /** 墙厚（米），来自 Body 中矩形剖面的 YDim 最小值；不可识别时取 0.25 m。 */
    public final double thicknessM;
    /** 墙高（米），来自挤出深度最大值。 */
    public final double heightM;
    public final double baseZ;

    public WallSegment(long entityId, String storey,
                       double x1, double y1, double x2, double y2,
                       double thicknessM, double heightM, double baseZ) {
        this.entityId = entityId;
        this.storey = storey;
        this.x1 = x1;
        this.y1 = y1;
        this.x2 = x2;
        this.y2 = y2;
        this.thicknessM = thicknessM;
        this.heightM = heightM;
        this.baseZ = baseZ;
    }

    public double lengthM() {
        return Math.hypot(x2 - x1, y2 - y1);
    }

    /** 与另一墙段是否近似同轴且相接（用于测试与去重诊断）。 */
    public boolean sameLineAs(WallSegment o) {
        double dx = x2 - x1;
        double dy = y2 - y1;
        double ox = o.x2 - o.x1;
        double oy = o.y2 - o.y1;
        return Math.abs(dx * oy - dy * ox) < 1e-6;
    }
}
