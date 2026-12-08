package com.masonfire.bim;

/** 楼板轮廓（B2）：世界米坐标多边形，扁平数组 {@code [x0,y0,x1,y1,...]}。 */
public final class Slab {

    public final long entityId;
    public final String storey;
    public final double[] polygonXY;
    public final double baseZ;
    public final double thicknessM;

    public Slab(long entityId, String storey, double[] polygonXY,
                double baseZ, double thicknessM) {
        this.entityId = entityId;
        this.storey = storey;
        this.polygonXY = polygonXY;
        this.baseZ = baseZ;
        this.thicknessM = thicknessM;
    }

    public int vertexCount() {
        return polygonXY.length / 2;
    }
}
