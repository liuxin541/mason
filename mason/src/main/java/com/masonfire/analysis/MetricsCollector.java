package com.masonfire.analysis;

import com.masonfire.agent.AgentMetrics;
import com.masonfire.agent.AgentState;
import com.masonfire.config.ScenarioConfig;
import com.masonfire.core.SimContext;
import com.masonfire.grid.Grid2D;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * PRD-PROD v2.6 §9 指标字典落地（FR-09）。
 *
 * <p>口径严格照 §9 表格：
 * <ul>
 *   <li>{@code evac_completion_time}：所有 evacuated Agent 的疏散时刻最大值；存在未疏散的
 *       stuck/incapacitated Agent 时记 {@code null} 并置 {@code incomplete}；空场景记 0；</li>
 *   <li>{@code exit_flow}：末窗口（{@code outputs.exitFlowWindowSeconds}）内通过该出口的人数
 *       除以窗口时长，按 exitId 聚合；</li>
 *   <li>{@code congestion_density}：cell 内活动 Agent 数 / cell 面积（m²），取全过程峰值；</li>
 *   <li>{@code smoke_exposure}：按 agentId 的累计 ppm·s；</li>
 *   <li>{@code reroute_count}：按 agentId 的出口重选次数；</li>
 *   <li>{@code incapacitated_count} / {@code stuck_agent_count} / {@code avg_waiting_steps}。</li>
 * </ul>
 *
 * <p>救援队（{@code rescue-*}）不计入上述任何以 agents.count 为分母的指标（AC-15-07）。
 */
public final class MetricsCollector {

    private MetricsCollector() {
    }

    /**
     * 写入全部指标。
     *
     * @param m             智能体模块快照；{@code null} 表示无 Agent 能力，指标保持 N/A
     * @param finalTime     仿真结束时刻（s）
     * @param dt            步长（s）
     * @param windowSeconds 出口流量窗口（s，{@code outputs.exitFlowWindowSeconds}）
     */
    public static void write(SimContext ctx, AgentMetrics m, double finalTime, double dt,
                             double windowSeconds) {
        int agentCount = m == null ? 0 : m.agentCount;

        if (agentCount == 0) {
            // §6.2.8 规则 3：空场景立即结束，evac_completion_time = 0
            ctx.runWriter.putMetric("evac_completion_time", 0.0);
            ctx.runWriter.putMetric("incomplete", false);
            return;
        }

        int evacuated = 0;
        int incapacitated = 0;
        int stuck = 0;
        long waitingSum = 0;
        double maxEvacTime = -1.0;
        boolean anyNotEvacuated = false;

        Map<String, Object> smoke = new LinkedHashMap<String, Object>();
        Map<String, Object> reroute = new LinkedHashMap<String, Object>();

        for (int i = 0; i < agentCount; i++) {
            AgentState st = AgentState.of(m.state[i]);
            waitingSum += m.waitingTotal[i];
            if (st == AgentState.INCAPACITATED) {
                incapacitated++;
            }
            if (st == AgentState.STUCK) {
                stuck++;
            }
            if (m.evacuationStep[i] >= 0) {
                evacuated++;
                double t = m.evacuationStep[i] * dt;
                if (t > maxEvacTime) {
                    maxEvacTime = t;
                }
            } else {
                anyNotEvacuated = true;
            }
            smoke.put(m.agentIds[i], round(m.smokeExposure[i]));
            reroute.put(m.agentIds[i], m.rerouteCount[i]);
        }

        boolean complete = !anyNotEvacuated && evacuated == agentCount;
        if (complete) {
            ctx.runWriter.putMetric("evac_completion_time", round(maxEvacTime));
        } else {
            ctx.runWriter.putMetric("evac_completion_time", null);
        }

        // exit_flow：末窗口通过人数 / 窗口时长（窗口固定并随 configHash 冻结）
        double win = windowSeconds > 0 ? windowSeconds : 10.0;
        double effectiveWin = Math.min(win, Math.max(finalTime, dt));
        if (effectiveWin <= 0) {
            effectiveWin = win;
        }
        Map<String, Object> exitFlow = new LinkedHashMap<String, Object>();
        for (ScenarioConfig.Exit ex : ctx.config.exits) {
            int inWindow = 0;
            for (int i = 0; i < agentCount; i++) {
                if (m.evacuationStep[i] < 0) {
                    continue;
                }
                if (!ex.exitId.equals(exitIdOf(ctx, m, i))) {
                    continue;
                }
                double t = m.evacuationStep[i] * dt;
                if (t + 1e-12 >= finalTime - effectiveWin) {
                    inWindow++;
                }
            }
            exitFlow.put(ex.exitId, round(inWindow / effectiveWin));
        }
        ctx.runWriter.putMetric("exit_flow", exitFlow);

        // congestion_density：按 cell 峰值的 人/m²
        Map<String, Object> congestion = new LinkedHashMap<String, Object>();
        Grid2D grid = ctx.grid;
        double area = ctx.config.grid.cellSizeM * ctx.config.grid.cellSizeM;
        if (area > 0 && m.peakActiveByCell != null) {
            for (int c = 0; c < m.peakActiveByCell.length; c++) {
                if (m.peakActiveByCell[c] <= 0) {
                    continue;
                }
                congestion.put(grid.ix(c) + "," + grid.iy(c), round(m.peakActiveByCell[c] / area));
            }
        }
        ctx.runWriter.putMetric("congestion_density", congestion);
        ctx.runWriter.putMetric("smoke_exposure", smoke);
        ctx.runWriter.putMetric("reroute_count", reroute);
        ctx.runWriter.putMetric("incapacitated_count", incapacitated);
        ctx.runWriter.putMetric("stuck_agent_count", stuck);
        ctx.runWriter.putMetric("avg_waiting_steps", round((double) waitingSum / agentCount));
        // §9：存在未疏散的 stuck/incapacitated 时 evac_completion_time=null → incomplete
        ctx.runWriter.putMetric("incomplete", !complete);
    }

    /** 疏散所在出口 id：优先按最终 cell 的出口归属（可靠），否则用 chosenExit。 */
    private static String exitIdOf(SimContext ctx, AgentMetrics m, int i) {
        int cell = m.cellIndex[i];
        if (cell >= 0) {
            String id = ctx.grid.exitIdAt(cell);
            if (id != null) {
                return id;
            }
        }
        short chosen = m.chosenExit[i];
        if (chosen >= 0 && chosen < ctx.config.exits.size()) {
            return ctx.config.exits.get(chosen).exitId;
        }
        return null;
    }

    private static double round(double v) {
        if (Double.isNaN(v) || Double.isInfinite(v)) {
            return 0.0;
        }
        return Math.round(v * 1_000_000.0) / 1_000_000.0;
    }
}
