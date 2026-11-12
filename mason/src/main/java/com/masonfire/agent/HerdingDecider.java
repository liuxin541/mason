package com.masonfire.agent;

import com.masonfire.grid.Grid2D;

/**
 * PRD-PROD v2.6 §6.2.7 从众（herding，Phase 3c）。
 *
 * <p>扫描 radius 内的 active agent，统计其 chosenExit 分布；若多数票 exit 与本 agent 不同
 * 且邻居数 ≥ minNeighbors，则把本 agent 的 chosenExit 改为多数 exit（facing 由后续
 * ExitChooser 重算覆盖）。
 *
 * <p>确定性：按 agentId 升序扫描，同票时取 exitIndex 最小。
 */
public final class HerdingDecider {

    private final Grid2D grid;
    private final AgentRecords records;
    private final int radius;
    private final int minNeighbors;
    private final double weight;

    public HerdingDecider(Grid2D grid, AgentRecords records,
                          int radius, int minNeighbors, double weight) {
        this.grid = grid;
        this.records = records;
        this.radius = radius;
        this.minNeighbors = minNeighbors;
        this.weight = weight;
    }

    /** 返回 agent i 应改为的 chosenExit；无从众返回原值。 */
    public int decide(int i) {
        AgentState st = records.state(i);
        if (!st.isActive()) return records.chosenExit[i];

        int cx = grid.ix(records.cellIndex[i]);
        int cy = grid.iy(records.cellIndex[i]);
        short current = records.chosenExit[i];

        // 统计各 exit 的邻居数
        java.util.HashMap<Short, Integer> counts = new java.util.HashMap<Short, Integer>();
        int totalNeighbors = 0;
        for (int j = 0; j < records.count; j++) {
            if (j == i) continue;
            AgentState s2 = records.state(j);
            if (!s2.isActive()) continue;
            int jx = grid.ix(records.cellIndex[j]);
            int jy = grid.iy(records.cellIndex[j]);
            int dist = Math.abs(jx - cx) + Math.abs(jy - cy);
            if (dist <= radius && dist > 0) {
                totalNeighbors++;
                short e = records.chosenExit[j];
                if (e >= 0) {
                    counts.merge(e, 1, Integer::sum);
                }
            }
        }

        if (totalNeighbors < minNeighbors) {
            return current;
        }

        // 找多数 exit
        short bestExit = current;
        int bestCount = counts.getOrDefault(current, 0);
        for (java.util.Map.Entry<Short, Integer> en : counts.entrySet()) {
            if (en.getValue() > bestCount
                    || (en.getValue() == bestCount && en.getKey() < bestExit)) {
                bestExit = en.getKey();
                bestCount = en.getValue();
            }
        }

        // 从众概率由 weight 控制（简化：weight >= 0.5 才实际跟随）
        if (bestCount >= minNeighbors && bestExit != current && weight >= 0.5) {
            return bestExit;
        }
        return current;
    }
}
