package com.masonfire.grid;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * PRD-PROD v2.6 §6.2.12 Grid 表示（D-08）。
 *
 * <p>三类并行数组 + 一个计算属性，索引统一为 {@code cellIndex = iy * nx + ix}：
 * <ul>
 *   <li>{@code byte[] cellType}：0=impassable, 1=floor, 2=exit, 3=door（静态）</li>
 *   <li>{@code short[] exitId}：仅 exit cell 有值，其余 -1（静态）</li>
 *   <li>{@code boolean[] fireBlocked}：火焰导致的动态不可通行（每步更新）</li>
 * </ul>
 *
 * <p>关键约束：{@code fireBlocked} 是独立数组，绝不改 {@code cellType}；
 * 出口是共享同一 exitId 的 cell 集合，不是一个 cell 也不是一条边。
 * M1 使用纯矩形网格，不接 {@code IntGrid3D}（3D→2D 提取挂账到 M2 前）。
 */
public final class Grid2D {

    public static final byte IMPASSABLE = 0;
    public static final byte FLOOR = 1;
    public static final byte EXIT = 2;
    public static final byte DOOR = 3;

    /** 硬上限 500×500（FR-01 规则 4），不可通过配置突破。 */
    public static final int HARD_MAX_NX = 500;
    public static final int HARD_MAX_NY = 500;

    private final int nx;
    private final int ny;
    private final byte[] cellType;
    private final short[] exitId;
    private final boolean[] fireBlocked;

    /** exit 序号 → 配置中的 exitId 字符串；下标与 exitId[] 中的值一致。 */
    private final List<String> exitIds = new ArrayList<String>();

    public Grid2D(int nx, int ny) {
        if (nx < 1 || ny < 1 || nx > HARD_MAX_NX || ny > HARD_MAX_NY) {
            throw new IllegalArgumentException("grid out of hard limit [1..500]: " + nx + "x" + ny);
        }
        this.nx = nx;
        this.ny = ny;
        int n = nx * ny;
        this.cellType = new byte[n];
        this.exitId = new short[n];
        this.fireBlocked = new boolean[n];
        for (int i = 0; i < n; i++) {
            exitId[i] = -1;
        }
    }

    /**
     * M1 的 json-geometry-v1 最小样例：矩形楼板，最外一圈为墙（impassable），
     * 内部为 floor。出口 cell 由配置 {@code exits[].cells} 单独标入。
     */
    public static Grid2D fromObstacleRows(int nx, int ny, java.util.List<String> rows) {
        Grid2D g = new Grid2D(nx, ny);
        for (int iy = 0; iy < ny; iy++) {
            String row = rows.get(iy);
            for (int ix = 0; ix < nx; ix++) {
                boolean wall = row.charAt(ix) == '1';
                g.cellType[g.index(ix, iy)] = wall ? IMPASSABLE : FLOOR;
            }
        }
        return g;
    }

    public static Grid2D rectangle(int nx, int ny) {
        Grid2D g = new Grid2D(nx, ny);
        for (int iy = 0; iy < ny; iy++) {
            for (int ix = 0; ix < nx; ix++) {
                boolean border = (ix == 0 || iy == 0 || ix == nx - 1 || iy == ny - 1);
                g.cellType[g.index(ix, iy)] = border ? IMPASSABLE : FLOOR;
            }
        }
        return g;
    }

    public int nx() {
        return nx;
    }

    public int ny() {
        return ny;
    }

    public int size() {
        return nx * ny;
    }

    /** 固定枚举顺序 {@code iy * nx + ix}。 */
    public int index(int ix, int iy) {
        return iy * nx + ix;
    }

    public int ix(int index) {
        return index % nx;
    }

    public int iy(int index) {
        return index / nx;
    }

    public boolean inBounds(int ix, int iy) {
        return ix >= 0 && iy >= 0 && ix < nx && iy < ny;
    }

    public byte cellTypeAt(int index) {
        return cellType[index];
    }

    public byte cellTypeAt(int ix, int iy) {
        return cellType[index(ix, iy)];
    }

    public void setCellType(int ix, int iy, byte type) {
        cellType[index(ix, iy)] = type;
    }

    public void setCellTypeAt(int index, byte type) {
        cellType[index] = type;
    }

    /** 计算属性：可通行 = floor/exit/door 且未被火焰阻断。 */
    public boolean isPassable(int index) {
        byte t = cellType[index];
        return (t == FLOOR || t == EXIT || t == DOOR) && !fireBlocked[index];
    }

    public boolean isPassable(int ix, int iy) {
        return inBounds(ix, iy) && isPassable(index(ix, iy));
    }

    /** 静态可通行（忽略 fireBlocked），用于生成初始位置 / 校验出口相邻。 */
    public boolean isStaticallyPassable(int index) {
        byte t = cellType[index];
        return t == FLOOR || t == EXIT || t == DOOR;
    }

    public boolean isFireBlocked(int index) {
        return fireBlocked[index];
    }

    /** @return 状态是否发生变化（用于输出 fire_block_changed 事件，AC-06-10）。 */
    public boolean setFireBlocked(int index, boolean blocked) {
        boolean old = fireBlocked[index];
        if (old != blocked) {
            fireBlocked[index] = blocked;
            return true;
        }
        return false;
    }

    public short exitIndexAt(int index) {
        return exitId[index];
    }

    public String exitIdAt(int index) {
        short idx = exitId[index];
        return idx < 0 ? null : exitIds.get(idx);
    }

    /** 注册一个出口 id；同名重复注册复用同一序号，保证 §6.2.12「exitId 唯一」。 */
    public int registerExitId(String id) {
        int existing = exitIds.indexOf(id);
        if (existing >= 0) {
            return existing;
        }
        exitIds.add(id);
        return exitIds.size() - 1;
    }

    /** 将一个出口 id 对应的所有 cell 标为 EXIT 并共享序号（§6.2.12 / AC-06-06）。 */
    public void markExitCells(String id, List<int[]> cells) {
        int idx = registerExitId(id);
        for (int[] c : cells) {
            if (!inBounds(c[0], c[1])) {
                throw new IllegalArgumentException("exit cell out of bounds: " + id + " " + c[0] + "," + c[1]);
            }
            int p = index(c[0], c[1]);
            cellType[p] = EXIT;
            exitId[p] = (short) idx;
        }
    }

    public List<String> exitIds() {
        return Collections.unmodifiableList(exitIds);
    }

    /**
     * FR-14 AC-14-07：关闭出口 cell —— 按 §6.2.12 把该 cell 置 {@link #IMPASSABLE} 并清除 exitId
     * （出口是 cell 集合，其余 cell 仍属同一 exitId）。
     *
     * @return 该 cell 原本是否为 EXIT
     */
    public boolean clearExitAt(int index) {
        if (cellType[index] != EXIT) {
            return false;
        }
        cellType[index] = IMPASSABLE;
        exitId[index] = -1;
        return true;
    }

    /**
     * 仍拥有至少一个 EXIT cell 的出口数（关闭的出口不计）。
     *
     * <p>V1.2：由 {@code facility.WindowPlugin.countActiveExits(Grid2D)} 下沉到网格自身——
     * 它只读 {@link #cellType}/{@link #exitId} 两个字段，是纯粹的网格查询，内核（出口计数基线、
     * manifest 的 {@code exitCountFinal}、{@code agent_reroute} 事件）不应为此依赖设施领域包。
     */
    public int countActiveExits() {
        boolean[] seen = new boolean[exitIds.size()];
        for (int i = 0; i < cellType.length; i++) {
            short id = exitId[i];
            if (id >= 0 && cellType[i] == EXIT) {
                seen[id] = true;
            }
        }
        int n = 0;
        for (boolean b : seen) {
            if (b) {
                n++;
            }
        }
        return n;
    }

    /**
     * 校验每个出口 cell 至少与一个可通行 cell 相邻（§6.2.12 约束 3 / CFG-013）。
     *
     * @return 首个不合法的 exitId，全部合法返回 null
     */
    public String firstInvalidExit() {
        for (int i = 0; i < cellType.length; i++) {
            if (cellType[i] != EXIT) {
                continue;
            }
            int x = ix(i);
            int y = iy(i);
            boolean adjacent = false;
            for (int d : Direction.FOUR_NEIGHBORS) {
                int ax = x + Direction.dx(d);
                int ay = y + Direction.dy(d);
                if (inBounds(ax, ay) && isStaticallyPassable(index(ax, ay))) {
                    adjacent = true;
                    break;
                }
            }
            if (!adjacent) {
                return exitIdAt(i);
            }
        }
        return null;
    }

    /** 按 index 升序列出全部静态可通行 cell（§6.2.9 步骤 1）。 */
    public int[] passableCellIndices() {
        int count = 0;
        for (int i = 0; i < cellType.length; i++) {
            if (isStaticallyPassable(i)) {
                count++;
            }
        }
        int[] result = new int[count];
        int k = 0;
        for (int i = 0; i < cellType.length; i++) {
            if (isStaticallyPassable(i)) {
                result[k++] = i;
            }
        }
        return result;
    }
}
