package com.masonfire.agent;

/**
 * 智能体侧指标快照（PRD-PROD v2.6 §9 指标字典的原始数据）。
 *
 * <p>内核（{@code com.masonfire.core}）不直接依赖 {@link AgentRecords} 的并行数组布局，
 * 只消费本快照，保证 {@code AgentModule} 契约稳定（MOD-001/002/003）。
 */
public final class AgentMetrics {

    public final int agentCount;
    /** agentId（agent-0000 形式），供按 agentId 聚合的指标使用。 */
    public final String[] agentIds;
    /** 疏散步数；-1 表示未疏散。 */
    public final int[] evacuationStep;
    /** 出口序号（-1 未选）。 */
    public final short[] chosenExit;
    /** 当前 cell（一维索引，-1 无）。 */
    public final int[] cellIndex;
    /** 累计烟气暴露 ppm·s。 */
    public final double[] smokeExposure;
    /** 累计 waiting 步数。 */
    public final int[] waitingTotal;
    /** 出口重选次数。 */
    public final int[] rerouteCount;
    /** 当前状态码（见 {@link AgentState}）。 */
    public final byte[] state;
    /** 是否全部处于终态（evacuated / incapacitated）。 */
    public final boolean allTerminal;
    /** 每 cell 活动 Agent 数的全过程峰值（拥堵密度分子）。 */
    public final int[] peakActiveByCell;

    public AgentMetrics(int agentCount, String[] agentIds, int[] evacuationStep, short[] chosenExit,
                        int[] cellIndex, double[] smokeExposure, int[] waitingTotal,
                        int[] rerouteCount, byte[] state, boolean allTerminal,
                        int[] peakActiveByCell) {
        this.agentCount = agentCount;
        this.agentIds = agentIds;
        this.evacuationStep = evacuationStep;
        this.chosenExit = chosenExit;
        this.cellIndex = cellIndex;
        this.smokeExposure = smokeExposure;
        this.waitingTotal = waitingTotal;
        this.rerouteCount = rerouteCount;
        this.state = state;
        this.allTerminal = allTerminal;
        this.peakActiveByCell = peakActiveByCell;
    }
}
