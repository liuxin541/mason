package com.masonfire.agent;

import com.masonfire.config.ConfigException;
import com.masonfire.grid.Grid2D;

import java.util.Random;

/**
 * PRD-PROD v2.6 §6.2.9 Agent 初始位置生成（D-07）。
 *
 * <p>两种模式：
 * <ul>
 *   <li>{@code explicit}：用配置 {@code agents.spawnCells[]}，校验数量/可通行/容量，
 *       违反返回 CFG-001</li>
 *   <li>{@code random}（默认）：收集静态可通行 cell，按 {@code cellIndex = iy*nx+ix}
 *       升序排列，Fisher-Yates 洗牌，按 cellCapacity 填充；可容纳数 &lt; count 返回 CFG-010</li>
 * </ul>
 *
 * <p>随机源用 {@link Random}（非 ThreadLocalRandom），保证跨 JVM 一致；
 * 种子 = {@code spawnSeed}（由 {@link com.masonfire.reproduce.SeedDeriver} 派生）。
 */
public final class SpawnPlacer {

    private SpawnPlacer() {}

    /**
     * 分配每个 agent 的初始 cell index。
     *
     * @return 长度为 agents.count 的数组，下标 i 对应 agent-000i
     * @throws ConfigException CFG-001（explicit 非法）/ CFG-010（可容纳数不足）
     */
    public static int[] place(Grid2D grid,
                              int count,
                              String spawnMode,
                              java.util.List<int[]> spawnCells,
                              int spawnSeed,
                              int cellCapacity) throws ConfigException {
        if (count == 0) {
            return new int[0];
        }
        if ("explicit".equals(spawnMode)) {
            return placeExplicit(grid, count, spawnCells, cellCapacity);
        }
        return placeRandom(grid, count, spawnSeed, cellCapacity);
    }

    private static int[] placeExplicit(Grid2D grid,
                                       int count,
                                       java.util.List<int[]> spawnCells,
                                       int cellCapacity) throws ConfigException {
        if (spawnCells == null || spawnCells.size() != count) {
            throw new ConfigException("CFG-001", "$.agents.spawnCells",
                    "explicit mode requires spawnCells length == agents.count (" + count + ")");
        }
        int[] result = new int[count];
        int[] perCellCount = new int[grid.size()];
        for (int i = 0; i < count; i++) {
            int[] c = spawnCells.get(i);
            if (c == null || c.length != 2 || !grid.inBounds(c[0], c[1])) {
                throw new ConfigException("CFG-001", "$.agents.spawnCells[" + i + "]",
                        "must be [ix,iy] in grid bounds");
            }
            int idx = grid.index(c[0], c[1]);
            if (!grid.isStaticallyPassable(idx)) {
                throw new ConfigException("CFG-001", "$.agents.spawnCells[" + i + "]",
                        "cell is not passable: " + c[0] + "," + c[1]);
            }
            result[i] = idx;
            perCellCount[idx]++;
        }
        for (int i = 0; i < perCellCount.length; i++) {
            if (perCellCount[i] > cellCapacity) {
                throw new ConfigException("CFG-001", "$.agents.spawnCells",
                        "cell " + i + " exceeds cellCapacity=" + cellCapacity);
            }
        }
        return result;
    }

    private static int[] placeRandom(Grid2D grid,
                                     int count,
                                     int spawnSeed,
                                     int cellCapacity) throws ConfigException {
        int[] cells = grid.passableCellIndices();
        int capacity = cells.length * cellCapacity;
        if (capacity < count) {
            throw new ConfigException("CFG-010", "$.agents",
                    "passable capacity " + capacity + " < agents.count " + count);
        }

        Random rnd = new Random(spawnSeed);
        // Fisher-Yates：i 从 n-1 到 1，j = rnd.nextInt(i+1)
        for (int i = cells.length - 1; i >= 1; i--) {
            int j = rnd.nextInt(i + 1);
            int t = cells[i];
            cells[i] = cells[j];
            cells[j] = t;
        }

        int[] result = new int[count];
        int[] perCellCount = new int[grid.size()];
        int cursor = 0;
        for (int i = 0; i < count; i++) {
            int cell = cells[cursor];
            while (perCellCount[cell] >= cellCapacity) {
                cursor++;
                cell = cells[cursor];
            }
            result[i] = cell;
            perCellCount[cell]++;
        }
        return result;
    }
}
