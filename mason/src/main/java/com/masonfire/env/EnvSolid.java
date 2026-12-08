package com.masonfire.env;

/**
 * environment-v1 契约里的一个结构化几何实体（solids[] 元素）。
 *
 * <p>坐标口径由 {@link EnvironmentSpec#SCALE_POLICY} 定死：{@code polygonXY} 一律是
 * <b>仿真局部米坐标</b>（相对网格原点，已扣除 {@code world.originOffset}），
 * 前端无需再做任何平移或缩放即可拼 BufferGeometry。IFC 世界坐标 → 局部坐标的换算
 * 只发生在 provider 内部，渲染层不参与。
 *
 * <p>与 {@code com.masonfire.bim.Solid3D} 的区别：后者是 IFC 世界米坐标、仅供 /bimGeometry
 * 建模视图消费；本类是跨 BIM / 体素 / 程序化三种后端的统一渲染契约。
 */
public final class EnvSolid {

    /** 实体类别：wall / column / slab / exit / room / fuel 等，仅供前端着色。 */
    public final String kind;
    public final String storey;
    /** 底面标高（米，Y-up 前的 IFC Z）。 */
    public final double baseZ;
    /** 挤出高度（米）。 */
    public final double heightM;
    /** 平面多边形，扁平数组 {@code [x0,y0,x1,y1,...]}，单位米，仿真局部坐标。 */
    public final double[] polygonXY;

    public EnvSolid(String kind, String storey, double baseZ, double heightM, double[] polygonXY) {
        this.kind = kind == null ? "wall" : kind;
        this.storey = storey == null ? "1F" : storey;
        this.baseZ = baseZ;
        this.heightM = heightM;
        this.polygonXY = polygonXY == null ? new double[0] : polygonXY;
    }

    public int vertexCount() {
        return polygonXY.length / 2;
    }
}
