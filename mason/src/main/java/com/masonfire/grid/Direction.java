package com.masonfire.grid;

/**
 * PRD-PROD v2.6 §6.2.13 方向编码（D-09 / AC-07-4x）。
 *
 * <p>8 方向顺时针从北开始；坐标系 x 向右增、y 向下增（与 MASON ObjectGrid2D 一致）。
 * 所有方向计算使用 {@code & 7} 位运算，不用 {@code % 8}。
 */
public enum Direction {

    N(0, 0, -1),
    NE(1, 1, -1),
    E(2, 1, 0),
    SE(3, 1, 1),
    S(4, 0, 1),
    SW(5, -1, 1),
    W(6, -1, 0),
    NW(7, -1, -1);

    private final int code;
    private final int dx;
    private final int dy;

    Direction(int code, int dx, int dy) {
        this.code = code;
        this.dx = dx;
        this.dy = dy;
    }

    public int code() {
        return code;
    }

    public int dx() {
        return dx;
    }

    public int dy() {
        return dy;
    }

    /** 方向码 → 枚举，越界抛 IllegalArgumentException。 */
    public static Direction of(int code) {
        int c = code & 7;
        for (Direction d : values()) {
            if (d.code == c) {
                return d;
            }
        }
        throw new IllegalArgumentException("illegal direction code: " + code);
    }

    public static int dx(int code) {
        return of(code).dx;
    }

    public static int dy(int code) {
        return of(code).dy;
    }

    /** 反向 = (d + 4) & 7。 */
    public static int opposite(int d) {
        return (d + 4) & 7;
    }

    /** 左转 90° = (d + 6) & 7。 */
    public static int left(int d) {
        return (d + 6) & 7;
    }

    /** 右转 90° = (d + 2) & 7。 */
    public static int right(int d) {
        return (d + 2) & 7;
    }

    /** 火焰传播的 4 邻域固定顺序：北 / 东 / 南 / 西（FR-03）。 */
    public static final int[] FOUR_NEIGHBORS = {0, 2, 4, 6};

    /**
     * 侧向绕行七方向候选（§6.2.13 修订顺序）：
     * 左前 &gt; 右前 &gt; 左 &gt; 右 &gt; 左后 &gt; 右后 &gt; 后。
     * 返回的是相对于 facing 的绝对方向码数组，长度为 7。
     */
    public static int[] lateralCandidates(int facing) {
        return new int[]{
                (facing + 7) & 7,  // 左前
                (facing + 1) & 7,  // 右前
                (facing + 6) & 7,  // 左
                (facing + 2) & 7,  // 右
                (facing + 5) & 7,  // 左后
                (facing + 3) & 7,  // 右后
                (facing + 4) & 7   // 后
        };
    }
}
