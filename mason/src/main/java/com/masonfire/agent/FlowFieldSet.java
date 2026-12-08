package com.masonfire.agent;

import com.masonfire.config.ScenarioConfig;
import com.masonfire.grid.Grid2D;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * 全部出口的流场 + 剂量场集合，L1 全局重算时一次性构建（O(nx·ny·E)，AC-07-06/07）。
 *
 * <p>持有每个出口一张 {@link FlowField} 与一张 {@link DoseField}，并保存重算时刻的
 * 烟气浓度快照（供 Phase 3 出口选择评分使用）。两次重算之间为「过时」快照，此为预期行为（§6.2.2）。
 *
 * <p>性能（AC-07-07 预算 200ms）：E 张流场彼此独立（各为 grid+smoke+出口 的纯函数，仅「其它出口视为墙」影响
 * 本场权重掩码）。一次性预算并共享：边存在性位掩码 / 烟气惩罚表 / 可通道与火焰阻断掩码 / 各出口 cell 列表 /
 * 基础权重场 {@code baseWp}（所有出口视为可通行）；每场只需把「其它出口」翻成墙（~e-1 个 cell），避免逐场 250k
 * 次重建权重。临时缓冲（权重 / 链表 / 桶头 / 已结算 / 沉淀序）按线程复用，输出数组预分配。
 *
 * <p>并行：E 张场理论上可跨核并行，但本负载为「内存延迟受限」——实测多线程因每场 ~4MB 工作集超出 LLC
 * 相互驱逐而慢于串行（500×500×20：串行 ~165ms vs 20 线程 ~230ms）。故默认串行，经
 * {@code -Dmason.flowfield.threads=N} 可显式开启并行。
 */
public final class FlowFieldSet {

    private final Grid2D grid;
    private final SmokePenalty penalty;
    private final List<FlowField> fields;
    private final List<DoseField> doses;
    private final double[] smokeSnapshot;
    private final int recomputeStep;

    public FlowFieldSet(Grid2D grid, ScenarioConfig cfg, double[] smoke, int step) {
        this.grid = grid;
        this.penalty = SmokePenalty.fromConfig(cfg);
        this.smokeSnapshot = smoke;
        this.recomputeStep = step;

        int n = grid.size();
        int e = grid.exitIds().size();

        // 一次性预算：边存在性位掩码 + 烟气惩罚表 + 静态可通行/火焰阻断掩码 + 各出口 cell 列表（E 张场共享）
        byte[] edge = FlowField.edgeMask(grid);
        int fldNx = grid.nx();
        float[] pen = new float[n];
        boolean[] floorOrDoorAll = new boolean[n];
        boolean[] fireBlocked = new boolean[n];
        int[][] exitCells = new int[e][];
        for (int x = 0; x < e; x++) {
            exitCells[x] = new int[0];
        }
        for (int i = 0; i < n; i++) {
            pen[i] = (float) penalty.compute(smoke[i]);
            byte t = grid.cellTypeAt(i);
            short ei = grid.exitIndexAt(i);
            // 可通行 = 地面/门 或 任一出口 cell（各场再按「其它出口视为墙」二次修正）
            floorOrDoorAll[i] = (t == Grid2D.FLOOR || t == Grid2D.DOOR) || ei >= 0;
            fireBlocked[i] = grid.isFireBlocked(i);
            if (ei >= 0) {
                exitCells[ei] = append(exitCells[ei], i);
            }
        }
        int wMax = FlowField.maxWeightShared(pen);
        int maxBucket = (grid.nx() + grid.ny()) * wMax + 2;
        // 基础权重场：所有出口均视为可通行（floorOrDoorAll）。各场只需把「其它出口」翻成墙（少量 cell），
        // 避免逐场 250k 次重建权重（占比曾达 fields 的 ~18%）。exitIndex 传 -2 使其永不等值。
        byte[] baseWp = new byte[n];
        FlowField.buildWpSharedInto(grid, -2, pen, floorOrDoorAll, fireBlocked, baseWp);
        // 烟气浓度一次性转 float[]，供 20 张 DoseField 共享读取（避免逐 cell double→float）
        float[] smokeF = new float[n];
        for (int i = 0; i < n; i++) {
            smokeF[i] = (float) smoke[i];
        }

        // 各出口输出数组预分配（持久持有）
        int[][] costOut = new int[e][n];
        short[][] dirOut = new short[e][n];
        float[][] doseOut = new float[e][n];
        // 沉淀序：每场一份精确长度数组（FlowField 与 DoseField 共享）
        int[][] orderBufs = new int[e][];

        // E 张场相互独立，理论上可跨核并行；但本负载为「内存延迟受限」——实测 4~20 线程因共享
        // 每场 ~4MB 工作集（cost/dir/nxt/settled/order）超出 LLC 而相互驱逐，反而慢于串行
        // （500×500×20：串行 ~200ms vs 20 线程 ~231ms）。故默认串行；需要时经
        // -Dmason.flowfield.threads=N 显式开启并行（大内存/小网格下可能受益）。
        int threads = Integer.getInteger("mason.flowfield.threads", 1);
        threads = Math.max(1, threads);
        if (e <= 1 || threads <= 1) {
            TempBuf buf = new TempBuf(n, maxBucket);
            for (int x = 0; x < e; x++) {
                computeField(grid, x, edge, fldNx, baseWp, exitCells, e, buf,
                        costOut[x], dirOut[x], doseOut[x], smokeF, orderBufs, maxBucket);
            }
        } else {
            final int fn = n;
            final int fmb = maxBucket;
            ThreadLocal<TempBuf> bufLocal = ThreadLocal.withInitial(() -> new TempBuf(fn, fmb));
            int poolSize = Math.min(e, threads);
            ExecutorService ex = Executors.newFixedThreadPool(poolSize);
            List<Future<?>> futures = new ArrayList<Future<?>>(e);
            for (int x = 0; x < e; x++) {
                final int exId = x;
                futures.add(ex.submit(() -> {
                    TempBuf buf = bufLocal.get();
                    computeField(grid, exId, edge, fldNx, baseWp, exitCells, e, buf,
                            costOut[exId], dirOut[exId], doseOut[exId], smokeF, orderBufs, fmb);
                    return null;
                }));
            }
            for (Future<?> f : futures) {
                try {
                    f.get();
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException(ie);
                } catch (ExecutionException ee) {
                    throw new RuntimeException(ee.getCause());
                }
            }
            ex.shutdown();
        }

        FlowField[] fArr = new FlowField[e];
        DoseField[] dArr = new DoseField[e];
        for (int x = 0; x < e; x++) {
            // 沉淀序只保留一份：FlowField 与 DoseField 共享同一数组，消除每场 2 次 1MB 冗余拷贝
            int[] order = orderBufs[x];
            fArr[x] = new FlowField(grid, x, costOut[x], dirOut[x], order);
            dArr[x] = new DoseField(doseOut[x]);
        }
        this.fields = Arrays.asList(fArr);
        this.doses = Arrays.asList(dArr);
    }

    /** 预算单出口流场到指定输出数组（使用给定线程私有临时缓冲）。 */
    private static void computeField(Grid2D grid, int exitIndex, byte[] edge, int fldNx, byte[] baseWp,
                                    int[][] exitCells, int e, TempBuf buf, int[] costOut, short[] dirOut,
                                    float[] doseOut, float[] smokeF, int[][] orderBufs, int maxBucket) {
        // 基础权重场拷贝 + 把「其它出口」翻成墙（每场仅 ~e-1 次写，替代逐场 250k 重建）
        System.arraycopy(baseWp, 0, buf.wp, 0, baseWp.length);
        for (int y = 0; y < e; y++) {
            if (y == exitIndex) {
                continue;
            }
            int[] cells = exitCells[y];
            for (int c : cells) {
                buf.wp[c] = 0;
            }
        }
        // 剂量表以 NaN 起底（不可达 cell 保持 NaN），随后在 Dijkstra 结算时刻就地写入
        Arrays.fill(doseOut, Float.NaN);
        int len = FlowField.computeShared(grid, exitIndex, edge, fldNx, buf.wp,
                costOut, dirOut, buf.nxt, buf.head, buf.settled, buf.orderBuf,
                exitCells[exitIndex], doseOut, smokeF);
        orderBufs[exitIndex] = Arrays.copyOf(buf.orderBuf, len);
    }

    private static int[] append(int[] a, int v) {
        int[] r = Arrays.copyOf(a, a.length + 1);
        r[a.length] = v;
        return r;
    }

    /** 线程私有临时缓冲，跨本线程处理的各出口场复用。 */
    private static final class TempBuf {
        final byte[] wp;
        final int[] nxt;
        /** 可增长 Dial 桶（B5-D1：BIM 绕行路径可能超过 (nx+ny)*wMax）。 */
        final FlowField.BucketHead head;
        final boolean[] settled;
        final int[] orderBuf;

        TempBuf(int n, int maxBucket) {
            wp = new byte[n];
            nxt = new int[n];
            head = new FlowField.BucketHead(maxBucket);
            settled = new boolean[n];
            orderBuf = new int[n];
        }
    }

    public FlowField field(int exitIndex) {
        return fields.get(exitIndex);
    }

    public DoseField dose(int exitIndex) {
        return doses.get(exitIndex);
    }

    public double[] smokeSnapshot() {
        return smokeSnapshot;
    }

    /** 流场代价快照时间戳（§6.2.2 关键约束 4），供回溯。 */
    public int recomputeStep() {
        return recomputeStep;
    }

    public int exitCount() {
        return fields.size();
    }
}
