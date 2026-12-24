package com.masonfire.agent;

import com.masonfire.field.ExitFlowModel;

import java.util.Arrays;

/**
 * PRD-PROD v2.6 §6.2.1 / §6.2.3 / §6.2.4 智能体并行数组。
 *
 * <p>与 {@link com.masonfire.grid.Grid2D} 同精神：所有 per-agent 状态用基本类型数组，
 * 避免对象数组与 HashMap；索引 = agentId 序号（agent-0000 → 0）。
 *
 * <p>数组布局：
 * <ul>
 *   <li>{@code cellIndex[]}：当前 cell（Grid2D 一维索引），终态后保留最后位置</li>
 *   <li>{@code state[]}：{@link AgentState#code()}</li>
 *   <li>{@code facing[]}：方向码 0..7（§6.2.13）</li>
 *   <li>{@code moveAccumulatorMilli[]}：整数毫 cell 累加器（§6.2.1，禁浮点累加）</li>
 *   <li>{@code waitingStreak[]}：连续 waiting 步数（L3 紧急重算触发）</li>
 *   <li>{@code stuckCounter[]}：cell 不变的连续 waiting 步数（stuck 判定）</li>
 *   <li>{@code smokeExposure[]}：累计 ppm·s</li>
 *   <li>{@code chosenExit[]}：当前选定的出口序号（-1 未选；Phase 3b 消费）</li>
 *   <li>{@code evacuationStep[]}：evacuated 时的步数（-1 未 evacuate）</li>
 * </ul>
 *
 * <p>cell 容量由 {@link #occupancyByCell} 单独管理（按 cell index 计数），
 * 与 agent 数组独立，以便 §6.2.4 串行移动时 O(1) 查/更。
 */
public final class AgentRecords {

    public final int count;
    public final int[] cellIndex;
    public final byte[] state;
    public final byte[] facing;
    public final int[] moveAccumulatorMilli;
    public final int[] waitingStreak;
    public final int[] stuckCounter;
    public final double[] smokeExposure;
    public final short[] chosenExit;
    public final int[] evacuationStep;

    /** 累计 waiting 步数（§9 指标字典 avg_waiting_steps 的分子）。 */
    public final int[] waitingTotal;

    /** 出口重选次数（§9 reroute_count）。 */
    public final int[] rerouteCount;

    /** cellIndex → 当前活动 Agent 数（含 incapacitated 占位，§6.2.3 规则 1）。 */
    public final int[] occupancyByCell;

    public AgentRecords(int count, int gridSize) {
        if (count < 0) {
            throw new IllegalArgumentException("count < 0");
        }
        this.count = count;
        this.cellIndex = new int[count];
        this.state = new byte[count];
        this.facing = new byte[count];
        this.moveAccumulatorMilli = new int[count];
        this.waitingStreak = new int[count];
        this.stuckCounter = new int[count];
        this.smokeExposure = new double[count];
        this.chosenExit = new short[count];
        this.evacuationStep = new int[count];
        this.waitingTotal = new int[count];
        this.rerouteCount = new int[count];
        this.occupancyByCell = new int[gridSize];

        Arrays.fill(cellIndex, -1);
        Arrays.fill(chosenExit, (short) -1);
        Arrays.fill(evacuationStep, -1);
        for (int i = 0; i < count; i++) {
            state[i] = AgentState.MOVING.code();
        }
    }

    public AgentState state(int i) {
        return AgentState.of(state[i]);
    }

    public void setState(int i, AgentState s) {
        state[i] = s.code();
    }

    /** agentId = {@code agent-%04d}（§6.2.9 规则 4）。 */
    public static String agentId(int i) {
        return String.format("agent-%04d", i);
    }

    public void occupy(int cellIdx) {
        occupancyByCell[cellIdx]++;
    }

    public void release(int cellIdx) {
        if (occupancyByCell[cellIdx] <= 0) {
            throw new IllegalStateException("release on empty cell " + cellIdx);
        }
        occupancyByCell[cellIdx]--;
    }

    public int occupancy(int cellIdx) {
        return occupancyByCell[cellIdx];
    }

    /**
     * 将 agent i 从 from 移到 to，更新 occupancy；调用方已通过容量检查。
     * 终态 agent 不参与移动，本方法只在 active agent 上调用。
     */
    public void moveAgent(int i, int from, int to) {
        if (from >= 0) {
            release(from);
        }
        cellIndex[i] = to;
        occupy(to);
    }

    /**
     * 进入出口后的「离开式移动」：释放原 cell，把位置记为出口 cell，但**不占用**它。
     *
     * <p>V1.0 用 {@link #moveAgent} 进入出口，终态 agent 于是永久占着出口 cell 的容量，
     * 出口在放行「容量」个人后彻底堵死（见 {@link ExitFlowModel} 的说明）。
     * 出口通行模型开启时改用本方法，出口吞吐由 {@link ExitFlowModel} 的服务率决定。
     */
    public void moveAgentLeaving(int i, int from, int to) {
        if (from >= 0) {
            release(from);
        }
        cellIndex[i] = to;
    }
}
