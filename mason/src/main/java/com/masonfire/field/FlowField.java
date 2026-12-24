package com.masonfire.field;

import com.masonfire.grid.Grid2D;

import java.util.Arrays;

/**
 * 单个出口的反向代价场（flow field），PRD §6.2.2 L1 / §6.2.10。
 *
 * <p>多源 Dijkstra 从出口 cell 反向扩散；边权 = 1（每 cell 网格距离）+ 进入 cell 的烟气惩罚，
 * 代价单位统一为「cell 数」。不使用逐 Agent A*（AC-07-08）。
 *
 * <pre>
 *   cost[exit]      = 0
 *   cost[cell]      = min_{4-邻居 nb} ( cost[nb] + 1 + smokePenalty(cell_enter) )
 *   dir[cell]       = 从 cell 指向「通往该出口的最廉价相邻 cell」的方向码（4 邻域 0/2/4/6）
 * </pre>
 *
 * <p>性能（AC-07-07 预算）：烟气惩罚量化为整数边权（{@link #SCALE}），代价恒为整数，采用 Dial 桶队列
 * （O(V+E+maxCost)、入桶/出桶 O(1)、桶数上界 {@code (nx+ny)·maxWeight}）；松弛循环仅数组读写、单数组权重
 * （{@code byte[]}）、4 邻域展开；邻居索引由「边存在性位掩码 {@code byte[]}」+ cell 偏移即时算出，避免 4 倍体量
 * 的整型邻居表随机读；出口 cell 列表预计算避免逐场全网格扫描。各场相互独立（由 {@link FlowFieldSet} 组织）。
 *
 * <p>不可达 cell：{@code cost = INF, dir = -1}；出口自身：{@code dir = -2}。
 * 内存布局：{@code cost} 用 {@code int[]}、{@code dir} 用 {@code short[]}、权重用 {@code byte[]}，索引 {@code iy*nx+ix}。
 */
public final class FlowField {

    /** 不可达 / 被阻断的代价哨兵（int 上界）。 */
    public static final int INF = Integer.MAX_VALUE;

    /**
     * 烟气惩罚量化比例：边权 = 1 + round(penalty · SCALE)。penalty∈[0,2) ⇒ 量化后 9 档（SCALE=4），
     * 既保留足够路由区分度，又令代价为整数以驱动 Dial 桶队列（Phase 2 机制；Phase 3 可再细化）。
     */
    private static final int SCALE = 4;

    /**
     * 反向方向码：邻居表 {@code nbr[]} 固定顺序 N(0)/E(1)/S(2)/W(3)，
     * nb 在 c 的第 k 方向时，从 nb 指向 c（朝出口）的方向码为 RD[k]；
     * 与 {@link com.masonfire.grid.Direction} 编码（N=0/E=2/S=4/W=6）一致：
     * N 的反向是 S(4)、E 的反向是 W(6)、S 的反向是 N(0)、W 的反向是 E(2)。
     */
    private static final short[] RD = {4, 6, 0, 2};

    /**
     * Dial 桶队列的可增长桶头（B5-D1 缺陷修复）。
     *
     * <p>原实现按 {@code (nx+ny)*wMax+2} 定长分配，隐含「最短路代价 ≤ 曼哈顿距离 × 最大边权」
     * 的假设；BIM 墙体造成的绕行会让最短路代价越过该上界（真实样例实测 119 vs 上界 119），
     * 触发 {@code ArrayIndexOutOfBoundsException}。这里改为按需倍增扩容，新增桶初始化为 -1，
     * 既保持常规场景的初始内存不变，又对任意绕行长度正确。
     */
    static final class BucketHead {
        int[] a;

        BucketHead(int initialSize) {
            a = new int[Math.max(2, initialSize)];
        }

        void ensure(int index) {
            if (index < a.length) {
                return;
            }
            int old = a.length;
            int next = Math.max(index + 1, old * 2);
            a = Arrays.copyOf(a, next);
            Arrays.fill(a, old, next, -1);
        }

        void reset() {
            Arrays.fill(a, -1);
        }
    }

    private final Grid2D grid;
    private final int exitIndex;
    private final int[] cost;
    private final short[] dir;
    /** 按代价非降序沉淀的 cell（Dijkstra 弹出次序），供 DoseField 拓扑序一次扫描。 */
    private final int[] settleOrder;

    /** 由已算好的 cost/dir/settleOrder 包装（热路径，避免重复计算与分配）。 */
    FlowField(Grid2D grid, int exitIndex, int[] cost, short[] dir, int[] settleOrder) {
        this.grid = grid;
        this.exitIndex = exitIndex;
        this.cost = cost;
        this.dir = dir;
        this.settleOrder = settleOrder;
    }

    /** 测试用构造：自行预算邻居表、权重表与出口 cell 列表。 */
    public FlowField(Grid2D grid, int exitIndex, double[] smoke, SmokePenalty penalty) {
        this.grid = grid;
        this.exitIndex = exitIndex;
        int n = grid.size();
        this.cost = new int[n];
        this.dir = new short[n];
        Arrays.fill(this.cost, INF);
        Arrays.fill(this.dir, (short) -1);
        byte[] edge = edgeMask(grid);
        int nx = grid.nx();
        float[] pen = new float[n];
        for (int i = 0; i < n; i++) {
            pen[i] = (float) penalty.compute(smoke[i]);
        }
        int wMax = maxWeight(pen);
        int maxBucket = (grid.nx() + grid.ny()) * wMax + 2;
        byte[] wp = new byte[n];
        buildWpInto(grid, exitIndex, pen, null, null, wp);
        int[] order = new int[n];
        int orderLen = compute(grid, exitIndex, edge, nx, wp,
                this.cost, this.dir, new int[n], new BucketHead(maxBucket), new boolean[n], order,
                null, null, null);
        this.settleOrder = Arrays.copyOf(order, orderLen);
    }

    /** 量化边权上界 = 1 + round(maxPenalty · SCALE)。penalty<2 ⇒ ≤ 9。 */
    private static int maxWeight(float[] pen) {
        float m = 0.0f;
        for (int i = 0; i < pen.length; i++) {
            float p = pen[i];
            if (p != Float.POSITIVE_INFINITY && p > m) {
                m = p;
            }
        }
        int w = 1 + (int) (m * SCALE + 0.5f);
        return w < 1 ? 1 : w;
    }

    /**
     * 合并「可穿越 + 整数边权」为单数组 wp（byte）：0 = 跳过（墙/其它出口/火焰阻断/烟气阻断），1.. = 边权。
     * floorOrDoor / fireBlocked 为共享预算掩码（测试路径传 null 时自行查询 grid）。
     */
    private static void buildWpInto(Grid2D grid, int exitIndex, float[] pen,
                                    boolean[] floorOrDoor, boolean[] fireBlocked, byte[] out) {
        int n = grid.size();
        boolean own = floorOrDoor == null;
        for (int i = 0; i < n; i++) {
            if (fireBlocked != null ? fireBlocked[i] : grid.isFireBlocked(i)) {
                out[i] = 0;
                continue;
            }
            boolean ok;
            if (own) {
                byte t = grid.cellTypeAt(i);
                ok = (t == Grid2D.FLOOR || t == Grid2D.DOOR)
                        || (t == Grid2D.EXIT && grid.exitIndexAt(i) == exitIndex);
            } else {
                ok = floorOrDoor[i] || grid.exitIndexAt(i) == exitIndex;
            }
            if (!ok) {
                out[i] = 0;
                continue;
            }
            float p = pen[i];
            if (p == Float.POSITIVE_INFINITY) {
                out[i] = 0; // 烟气阻断 cell，流场绕过
                continue;
            }
            int w = 1 + (int) (p * SCALE + 0.5f);
            out[i] = (byte) (w > 127 ? 127 : w);
        }
    }

    /**
     * 整数代价 Dial 桶队列多源 Dijkstra 反向扩散，写入 costOut/dirOut，填充 tOrder（返回沉淀长度）。
     * edge 为预计算的边存在性位掩码（bit0=N/bit1=E/bit2=S/bit3=W），避免 4 倍体量的整型邻居表；
     * 邻居索引由 cell ±偏移（{@code -nx,+1,+nx,-1}）即时算出。exitCells 为预计算的出口 cell 索引列表
     * （null 时逐场全网格扫描，仅测试路径）。
     */
    private static int compute(Grid2D grid, int exitIndex, byte[] edge, int nx, byte[] wp,
                               int[] costOut, short[] dirOut,
                               int[] tNxt, BucketHead head, boolean[] tSettled, int[] tOrder,
                               int[] exitCells, float[] doseOut, float[] smokeF) {
        int n = grid.size();
        Arrays.fill(costOut, INF);
        head.reset();
        Arrays.fill(tSettled, false);
        // Dial 桶数组提到局部变量：BucketHead.a 是「可扩容字段」，热循环里直接写 head.a[x] 会让
        // JIT 无法把数组引用提升为循环不变量，每条松弛都多一次字段加载且边界检查无法共用
        // （实测把流场从 161~167ms 拖回 ~202ms）。这里只缓存引用，扩容的极少数情况才回写刷新。
        int[] ha = head.a;
        // 剂量回溯的 cell 偏移（d>>1 → N/E/S/W），仅在需要剂量时构造
        final int[] doff = (doseOut != null) ? new int[]{-nx, 1, nx, -1} : null;

        int current = 0;
        int remaining = 0;
        int maxCost = 0;

        if (exitCells != null) {
            for (int ec : exitCells) {
                costOut[ec] = 0;
                dirOut[ec] = -2;
                tNxt[ec] = ha[0];
                ha[0] = ec;
                remaining++;
            }
        } else {
            for (int i = 0; i < n; i++) {
                if (grid.exitIndexAt(i) == exitIndex) {
                    costOut[i] = 0;
                    dirOut[i] = -2;
                    tNxt[i] = ha[0];
                    ha[0] = i;
                    remaining++;
                }
            }
        }

        int orderLen = 0;
        while (remaining > 0) {
            while (current <= maxCost && ha[current] == -1) {
                current++;
            }
            if (current > maxCost) {
                break;
            }
            int cell = ha[current];
            ha[current] = tNxt[cell];
            remaining--;
            if (tSettled[cell]) {
                continue; // 惰性删除：已结算过
            }
            tSettled[cell] = true;
            tOrder[orderLen++] = cell;
            // 剂量场随结算同轨求值：dir 在弹出时已定型，且 next 代价严格更小（w≥1）必已结算，
            // 故 dose[next] 必为已算值。递推式与操作数顺序同 DoseField 全表回溯，结果逐位一致。
            if (doseOut != null) {
                int dd = dirOut[cell];
                doseOut[cell] = (dd == -2) ? 0.0f : smokeF[cell] + doseOut[cell + doff[dd >> 1]];
            }
            int cc = costOut[cell];
            int m = edge[cell] & 0xFF;
            // 4 邻域展开：N(0,-nx)/E(1,+1)/S(2,+nx)/W(3,-1)，方向码由 RD[k] 反向给出
            int nb0 = (m & 1) != 0 ? cell - nx : -1;
            if (nb0 >= 0) { int w = wp[nb0] & 0xFF; if (w > 0) { int cand = cc + w; if (cand < costOut[nb0]) { costOut[nb0] = cand; dirOut[nb0] = RD[0]; if (cand > maxCost) maxCost = cand; if (cand >= ha.length) { head.ensure(cand); ha = head.a; } tNxt[nb0] = ha[cand]; ha[cand] = nb0; remaining++; } } }
            int nb1 = (m & 2) != 0 ? cell + 1 : -1;
            if (nb1 >= 0) { int w = wp[nb1] & 0xFF; if (w > 0) { int cand = cc + w; if (cand < costOut[nb1]) { costOut[nb1] = cand; dirOut[nb1] = RD[1]; if (cand > maxCost) maxCost = cand; if (cand >= ha.length) { head.ensure(cand); ha = head.a; } tNxt[nb1] = ha[cand]; ha[cand] = nb1; remaining++; } } }
            int nb2 = (m & 4) != 0 ? cell + nx : -1;
            if (nb2 >= 0) { int w = wp[nb2] & 0xFF; if (w > 0) { int cand = cc + w; if (cand < costOut[nb2]) { costOut[nb2] = cand; dirOut[nb2] = RD[2]; if (cand > maxCost) maxCost = cand; if (cand >= ha.length) { head.ensure(cand); ha = head.a; } tNxt[nb2] = ha[cand]; ha[cand] = nb2; remaining++; } } }
            int nb3 = (m & 8) != 0 ? cell - 1 : -1;
            if (nb3 >= 0) { int w = wp[nb3] & 0xFF; if (w > 0) { int cand = cc + w; if (cand < costOut[nb3]) { costOut[nb3] = cand; dirOut[nb3] = RD[3]; if (cand > maxCost) maxCost = cand; if (cand >= ha.length) { head.ensure(cand); ha = head.a; } tNxt[nb3] = ha[cand]; ha[cand] = nb3; remaining++; } } }
        }
        return orderLen;
    }

    /**
     * 预计算每个 cell 的 4 邻域存在性位掩码（bit0=N/bit1=E/bit2=S/bit3=W）。
     * 邻居索引由 cell ±偏移即时算出，避免 4× 体量的整型邻居表（节省 1MB 随机读流量）。
     */
    static byte[] edgeMask(Grid2D g) {
        int n = g.size();
        int nx = g.nx();
        int ny = g.ny();
        byte[] m = new byte[n];
        for (int i = 0; i < n; i++) {
            int cx = i % nx;
            int cy = i / nx;
            int b = 0;
            if (cy > 0) b |= 1;
            if (cx < nx - 1) b |= 2;
            if (cy < ny - 1) b |= 4;
            if (cx > 0) b |= 8;
            m[i] = (byte) b;
        }
        return m;
    }

    public float costAt(int index) {
        return cost[index];
    }

    /** 方向码 0/2/4/6（朝出口）；不可达 -1；出口自身 -2。 */
    public int directionAt(int index) {
        return dir[index];
    }

    public boolean isReachable(int index) {
        return cost[index] < INF;
    }

    public int[] settleOrder() {
        return settleOrder;
    }

    /** 方向数组（迁移到 {@code com.masonfire.field} 后为跨包热路径，供 DoseField / CrowdField 直接读取）。 */
    public short[] dirArray() {
        return dir;
    }

    public int exitIndex() {
        return exitIndex;
    }

    // 包级可见，供 FlowFieldSet 复用预算
    static void buildWpSharedInto(Grid2D grid, int exitIndex, float[] pen,
                                  boolean[] floorOrDoor, boolean[] fireBlocked, byte[] out) {
        buildWpInto(grid, exitIndex, pen, floorOrDoor, fireBlocked, out);
    }

    static int computeShared(Grid2D grid, int exitIndex, byte[] edge, int nx, byte[] wp,
                             int[] costOut, short[] dirOut,
                             int[] tNxt, BucketHead head, boolean[] tSettled, int[] tOrder,
                             int[] exitCells, float[] doseOut, float[] smokeF) {
        return compute(grid, exitIndex, edge, nx, wp, costOut, dirOut, tNxt, head, tSettled,
                tOrder, exitCells, doseOut, smokeF);
    }

    static int maxWeightShared(float[] pen) {
        return maxWeight(pen);
    }
}
