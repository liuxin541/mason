package com.masonfire.agent;

import com.masonfire.grid.Grid2D;

import java.util.Arrays;

/**
 * 单个出口的全场累积暴露剂量表 {@code doseField[e][cell]}（ppm·cell），PRD §6.2.2 L1 / §4.6。
 *
 * <p>沿流场 direction 从 cell 回溯到出口，累加沿途 {@code smokeSnapshot}（含起点、不含出口 cell）。
 * 与流场同布局（{@code float[]}，索引 {@code iy*nx+ix}），计入 {@code flowfieldMemoryBudgetMB}。
 *
 * <p>复杂度 O(nx·ny·E)：随 {@link FlowField#settleOrder()} 的拓扑序（代价非降序）反向一次线性扫描，
 * 不退化成 O(Agent 数 × 出口数 × 路径长度)。Agent 出口选择按 {@code (exitId, cell)} O(1) 查表（Phase 3）。
 *
 * <p>性能：热循环零方法调用——方向码 {@code d∈{0,2,4,6}} 直接映射为 cell 偏移（N:-nx / E:+1 / S:+nx / W:-1），
 * 烟气浓度由调用方一次性转 {@code float[]} 后复用，避免逐 cell 的 {@code double→float} 转换与 {@link
 * com.masonfire.grid.Grid2D#index(int,int)} 调用。
 */
public final class DoseField {

    private final float[] dose; // NaN 表示不可达

    /** 测试 / 外部入口：自 FlowField 取数组并转换烟气为 float（非热路径）。 */
    public DoseField(Grid2D grid, FlowField field, double[] smoke) {
        this(grid.nx(), field.settleOrder(), field.dirArray(), toFloat(smoke));
    }

    /** 热路径：直接包装已在 Dijkstra 结算时刻算好的剂量数组（与流场共享一次遍历，零额外回溯）。 */
    DoseField(float[] dose) {
        this.dose = dose;
    }

    /**
     * 兼容路径（测试 / 单场自算）：以「沉淀序 + 方向数组 + float 烟气」独立回溯一次。
     *
     * <p>生产热路径不再走这里——{@link FlowFieldSet} 把剂量并入 Dijkstra 结算时刻，
     * 省去每场一遍全网格回溯；本构造器保留给针对单场语义的单元测试。
     *
     * <p>方向码 d∈{0,2,4,6} 经 {@code d>>1}∈{0,1,2,3} 映射到偏移 {@code {-nx,+1,+nx,-1}}（N/E/S/W），
     * 以 L1 内的小数组查表取代 switch 分支，避免方向变化引起的分支误预测。正确流场下 {@code dose[next]}
     * 必为有限值（next 更早结算），故省去逐 cell 的 NaN 判定。
     */
    DoseField(int nx, int[] order, short[] dir, float[] smokeF) {
        int n = smokeF.length;
        this.dose = new float[n];
        Arrays.fill(dose, Float.NaN);
        final int[] off = {-nx, 1, nx, -1}; // d>>1 → N/E/S/W 偏移
        for (int k = 0; k < order.length; k++) {
            int cell = order[k];
            int d = dir[cell];
            if (d == -2) {          // 出口自身：路径为空
                dose[cell] = 0.0f;
                continue;
            }
            if (d < 0) {            // -1 不可达（正确流场下不出现，防御性）
                continue;
            }
            dose[cell] = smokeF[cell] + dose[cell + off[d >> 1]];
        }
    }

    private static float[] toFloat(double[] smoke) {
        float[] f = new float[smoke.length];
        for (int i = 0; i < smoke.length; i++) {
            f[i] = (float) smoke[i];
        }
        return f;
    }

    /** 从 cell 沿出口 e 的流场回溯到出口的累积 ppm·cell；不可达返回 NaN。 */
    public float doseAt(int cell) {
        return dose[cell];
    }

    public boolean isReachable(int cell) {
        return !Float.isNaN(dose[cell]);
    }
}
