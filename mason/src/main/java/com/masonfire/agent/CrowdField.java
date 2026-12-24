package com.masonfire.agent;

import com.masonfire.field.FlowField;
import com.masonfire.field.FlowFieldSet;

import com.masonfire.grid.Grid2D;

import java.util.Arrays;

/**
 * PRD-PROD v2.6 §6.2 规则 8 拥堵项 C(e)（Phase 3c 完善版）。
 *
 * <p>对每个出口 e，按 {@link FlowField#settleOrder()} 拓扑序回溯路径，给出「从 cell 沿路径
 * 到出口的平均密度」：
 * <pre>
 *   pathCrowd[e][exitCell] = 0
 *   pathCrowd[e][cell]     = (pathCrowd[e][next] * pathLen[e][next] + density[cell])
 *                            / (pathLen[e][next] + 1)
 *   pathLen[e][cell]       = pathLen[e][next] + 1
 * </pre>
 *
 * <p>每步 {@link #update(int[])} 后调用 {@link #rebuildPaths(FlowFieldSet)} 刷新。
 *
 * <p><b>性能（V1.0 大优化）</b>：原实现每步都重分配 E×n float + E×n int 并做「dir 读 + pl[next] 读 +
 * pc[next] 读 + pl 写」的全网格回溯（500×500×20 每步 ≈ 40MB 分配、21~22ms）。现分三层治理：
 * <ol>
 *   <li><b>结构量外提</b>：依赖只看流场的 {@code pathLen} 与回溯方向只随流场变化（每
 *       {@code recomputeInterval} 步一次），打包进单个 {@code int}（高 30 位长度、低 2 位方向），
 *       每步热循环因此只剩「读 packed + 读 pc[next] + 写 pc」，随机访存由 4 次降到 2 次；</li>
 *   <li><b>零分配</b>：pathCrowd / packed 按出口数一次性分配，逐场复用，不再每步 40MB；</li>
 *   <li><b>无变化跳过</b>：密度数组未变且流场未换时直接返回（静默步、全员就位步常见）。</li>
 * </ol>
 * 递推式与操作数顺序与原实现完全一致，故结果逐位相同（已用全网格比特级校验和交叉验证）。
 *
 * <p>内存 E×n float + E×n int；500×500×20 ≈ 40MB，在 agentMemoryBudgetMB 内（与优化前一致）。
 */
public final class CrowdField {

    private final Grid2D grid;
    private final int cellCapacity;
    private final float[] density;

    /** 路径平均密度（每步按拓扑序刷新）。 */
    private float[][] pathCrowd;
    /**
     * 结构量打包：{@code (pathLen << 2) | (方向索引 d>>1)}。
     * 出口自身 {@code = 0}（长度 0，方向索引 0 无意义）。
     */
    private int[][] packed;
    /** 各出口沉淀序（直接引用 FlowField 的数组，不拷贝）。 */
    private int[][] orders;

    /** 结构来源：实例更换即需重建 packed/orders。 */
    private FlowFieldSet lastSet;
    /** 密度是否较上次刷新有变化（与 lastSet 一起决定能否直接跳过）。 */
    private boolean densityDirty = true;

    public CrowdField(Grid2D grid, int cellCapacity) {
        this.grid = grid;
        this.cellCapacity = cellCapacity;
        this.density = new float[grid.size()];
    }

    /** 每步根据 occupancyByCell 重算当前 cell 密度（值未变化时不置脏）。 */
    public void update(int[] occupancyByCell) {
        final int cap = Math.max(1, cellCapacity);
        final float[] d = this.density;
        boolean changed = false;
        for (int i = 0; i < d.length; i++) {
            float v = Math.min(1.0f, (float) occupancyByCell[i] / cap);
            if (v != d[i]) {
                d[i] = v;
                changed = true;
            }
        }
        if (changed) {
            densityDirty = true;
        }
    }

    /** 每步（以及流场重算后）调用：按拓扑序刷新路径平均密度表。 */
    public void rebuildPaths(FlowFieldSet set) {
        int e = set.exitCount();
        int n = grid.size();
        if (e == 0) {
            pathCrowd = null;
            packed = null;
            orders = null;
            lastSet = null;
            return;
        }

        boolean structureChanged = set != lastSet;
        if (structureChanged || pathCrowd == null
                || pathCrowd.length != e || pathCrowd[0].length != n) {
            if (pathCrowd == null || pathCrowd.length != e || pathCrowd[0].length != n) {
                pathCrowd = new float[e][n];
                packed = new int[e][n];
                orders = new int[e][];
            }
            rebuildStructure(set);
            lastSet = set;
            structureChanged = true;
        }
        if (!structureChanged && !densityDirty) {
            return;   // 密度与结构都没变：上一步的结果仍然成立
        }
        densityDirty = false;

        // 每步热循环：顺序读 order，随机读 packed[cell] 与 pc[next]，随机写 pc[cell]
        final int nx = grid.nx();
        final int[] off = {-nx, 1, nx, -1};
        final float[] dens = density;
        for (int x = 0; x < e; x++) {
            final float[] pc = pathCrowd[x];
            final int[] pk = packed[x];
            final int[] order = orders[x];
            for (int k = 0; k < order.length; k++) {
                int cell = order[k];
                int p = pk[cell];
                int len = p >>> 2;
                if (len == 0) {
                    pc[cell] = 0.0f;    // 出口自身：路径为空
                    continue;
                }
                int next = cell + off[p & 3];
                int lenNext = len - 1;
                pc[cell] = (pc[next] * lenNext + dens[cell]) / len;
            }
        }
    }

    /** 结构性重建：packed（长度 + 方向索引）+ 沉淀序引用 + pc 归零。仅在流场实例更换时执行。 */
    private void rebuildStructure(FlowFieldSet set) {
        int e = set.exitCount();
        int nx = grid.nx();
        final int[] off = {-nx, 1, nx, -1};
        for (int x = 0; x < e; x++) {
            FlowField ff = set.field(x);
            int[] order = ff.settleOrder();
            short[] dir = ff.dirArray();
            int[] pk = packed[x];
            orders[x] = order;
            Arrays.fill(pk, 0);
            for (int k = 0; k < order.length; k++) {
                int cell = order[k];
                int d = dir[cell];
                if (d < 0) {                    // 出口自身（-2）或防御性不可达：长度 0
                    pk[cell] = 0;
                    continue;
                }
                int next = cell + off[d >> 1];
                int len = (pk[next] >>> 2) + 1;  // next 更早结算，已算好
                pk[cell] = (len << 2) | (d >> 1);
            }
            Arrays.fill(pathCrowd[x], 0.0f);     // 未覆盖 cell（不可达）语义为 0
        }
    }

    /** 当前 cell 密度（保留接口）。 */
    public float densityAt(int cell) {
        return density[cell];
    }

    /** 沿出口 e 路径的平均拥堵密度（0..1）；不可达或无流场返回 0。 */
    public float pathCrowdAt(int exitIndex, int cell) {
        if (pathCrowd == null || exitIndex < 0 || exitIndex >= pathCrowd.length
                || cell < 0 || cell >= pathCrowd[exitIndex].length) {
            return 0.0f;
        }
        return pathCrowd[exitIndex][cell];
    }
}
