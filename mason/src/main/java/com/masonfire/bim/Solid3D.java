package com.masonfire.bim;

/**
 * 3D 几何表条目（B4）：仅用于建模视图，不参与仿真状态。
 *
 * <p>{@code polygonXY} 为世界米坐标的扁平数组 {@code [x0,y0,x1,y1,...]}；
 * {@code baseZ} 为该体底面标高（米），{@code heightM} 为挤出高度（米）。
 */
public final class Solid3D {

    public final String kind;
    public final String storey;
    public final double[] polygonXY;
    public final double baseZ;
    public final double heightM;

    public Solid3D(String kind, String storey, double[] polygonXY,
                   double baseZ, double heightM) {
        this.kind = kind;
        this.storey = storey;
        this.polygonXY = polygonXY;
        this.baseZ = baseZ;
        this.heightM = heightM;
    }

    public int vertexCount() {
        return polygonXY.length / 2;
    }
}
