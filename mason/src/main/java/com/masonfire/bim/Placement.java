package com.masonfire.bim;

import java.util.Locale;

/**
 * 世界坐标放置变换（B2）：平移 + 绕 Z 轴的 2D 旋转。
 *
 * <p>由 {@code IFCLOCALPLACEMENT} 父链递归求解；每个
 * {@code IFCAXIS2PLACEMENT3D} 的 RefDirection 给出局部 X 轴方向、
 * Axis 给出局部 Z 轴（本版只处理 Z 向）。组合公式：
 * {@code world = parent.world + parent.R · child.translation}，
 * 旋转角相加。所有平移量已是米。
 */
public final class Placement {

    public static final Placement IDENTITY = new Placement(0, 0, 0, 1, 0);

    public final double x;
    public final double y;
    public final double z;
    /** 局部 X 轴旋转的 cos / sin。 */
    public final double cos;
    public final double sin;

    public Placement(double x, double y, double z, double cos, double sin) {
        this.x = x;
        this.y = y;
        this.z = z;
        this.cos = cos;
        this.sin = sin;
    }

    public static Placement fromAngle(double x, double y, double z, double angleRad) {
        return new Placement(x, y, z, Math.cos(angleRad), Math.sin(angleRad));
    }

    /** 把父坐标系中的子放置组合成世界放置。 */
    public Placement compose(Placement child) {
        double wx = x + cos * child.x - sin * child.y;
        double wy = y + sin * child.x + cos * child.y;
        double wz = z + child.z;
        double c = cos * child.cos - sin * child.sin;
        double s = sin * child.cos + cos * child.sin;
        return new Placement(wx, wy, wz, c, s);
    }

    /** 把局部点变换到世界坐标，返回 {@code [x,y,z]}（米）。 */
    public double[] apply(double lx, double ly, double lz) {
        return new double[]{x + cos * lx - sin * ly, y + sin * lx + cos * ly, z + lz};
    }

    public double angleRad() {
        return Math.atan2(sin, cos);
    }

    @Override
    public String toString() {
        return String.format(Locale.ROOT, "Placement(%.3f,%.3f,%.3f; %.1fdeg)",
                x, y, z, Math.toDegrees(angleRad()));
    }
}
