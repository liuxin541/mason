package com.masonfire.analysis;

/**
 * 指标计算的输入快照（V1.2 内核解耦）。
 *
 * <p>内核侧的 {@link MetricsCollector} 只按数组读、不解释任何领域状态编码，因此这里把
 * "这个 agent 是否失能 / 是否 stuck"提前算成布尔数组，由领域侧（{@code AgentMetrics.toSnapshot()}）
 * 完成状态码到语义的翻译。代价是每次收尾多两个 {@code boolean[agentCount]}，只在 finalize
 * 执行一次，相对可忽略。
 *
 * <p>字段口径与 PRD-PROD §9 指标字典一致，不新增、不改名，避免输出值出现差异。
 */
public final class MetricSnapshot {

    public final int agentCount;
    /** agentId（{@code agent-0000} 形式），供按 agentId 聚合的指标使用。 */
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
    /** 该 agent 当前是否失能（{@code incapacitated_count} 的分子）。 */
    public final boolean[] incapacitated;
    /** 该 agent 当前是否 stuck（{@code stuck_agent_count} 的分子）。 */
    public final boolean[] stuck;
    /** 每 cell 活动 agent 数的全过程峰值（拥堵密度分子）；无数据为 null。 */
    public final int[] peakActiveByCell;

    public MetricSnapshot(int agentCount, String[] agentIds, int[] evacuationStep, short[] chosenExit,
                          int[] cellIndex, double[] smokeExposure, int[] waitingTotal,
                          int[] rerouteCount, boolean[] incapacitated, boolean[] stuck,
                          int[] peakActiveByCell) {
        this.agentCount = agentCount;
        this.agentIds = agentIds;
        this.evacuationStep = evacuationStep;
        this.chosenExit = chosenExit;
        this.cellIndex = cellIndex;
        this.smokeExposure = smokeExposure;
        this.waitingTotal = waitingTotal;
        this.rerouteCount = rerouteCount;
        this.incapacitated = incapacitated;
        this.stuck = stuck;
        this.peakActiveByCell = peakActiveByCell;
    }
}
