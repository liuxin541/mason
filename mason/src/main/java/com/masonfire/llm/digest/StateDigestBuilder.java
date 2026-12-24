package com.masonfire.llm.digest;

import com.masonfire.analysis.MetricSnapshot;
import com.masonfire.config.ScenarioConfig;
import com.masonfire.core.SimContext;
import com.masonfire.grid.Grid2D;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 从 {@link SimContext} 构造 {@link StateDigest}（纯函数，无副作用，可单测）。
 *
 * <p>**必须在步进线程上调用**（读的是正在被步进更新的 {@code ctx}）；产出的摘要不可变，
 * 之后可以交给任意线程（例如 LLM 调用线程）安全读取。
 *
 * <p>口径与 PRD §9 指标字典保持一致： evacuated / incapacitated / stuck / reroute / smoke_exposure
 * 与 {@code MetricsCollector} 同义；出口归属采用同样的「最终 cell 的出口归属优先，其次 chosenExit」规则。
 */
public final class StateDigestBuilder {

    private static final int HOT_CELL_LIMIT = 3;

    private StateDigestBuilder() {
    }

    public static StateDigest build(SimContext ctx, int flowWindowSteps) {
        return build(ctx, flowWindowSteps, StateDigest.Trends.NONE, Collections.<StateDigest.Event>emptyList());
    }

    public static StateDigest build(SimContext ctx, int flowWindowSteps,
                                    StateDigest.Trends trends, List<StateDigest.Event> events) {
        int step = ctx.step;
        double dt = ctx.dt;
        int win = flowWindowSteps > 0 ? flowWindowSteps : 50;
        double winSeconds = win * dt;
        if (winSeconds <= 0) {
            winSeconds = 1.0;
        }

        MetricSnapshot m = snapshot(ctx);
        int n = m == null ? 0 : m.agentCount;

        int evacuated = 0;
        int incapacitated = 0;
        int stuck = 0;
        int active = 0;
        long waitSum = 0;
        int reroutes = 0;
        for (int i = 0; i < n; i++) {
            waitSum += m.waitingTotal[i];
            reroutes += m.rerouteCount[i];
            if (m.incapacitated[i]) {
                incapacitated++;
            }
            if (m.stuck[i]) {
                stuck++;
            }
            if (m.evacuationStep[i] >= 0) {
                evacuated++;
            } else if (!m.incapacitated[i]) {
                active++;
            }
        }
        double avgWaiting = n == 0 ? 0.0 : (double) waitSum / n;

        // ---- 烟气暴露分位 ----
        double mean = 0.0, p50 = 0.0, p90 = 0.0, max = 0.0;
        if (n > 0) {
            double[] ex = new double[n];
            double sum = 0.0;
            for (int i = 0; i < n; i++) {
                ex[i] = m.smokeExposure[i];
                sum += ex[i];
            }
            Arrays.sort(ex);
            mean = sum / n;
            p50 = quantile(ex, 0.50);
            p90 = quantile(ex, 0.90);
            max = ex[n - 1];
        }

        // ---- 出口 ----
        Map<String, Integer> evacByExit = new HashMap<String, Integer>();
        Map<String, Integer> recentByExit = new HashMap<String, Integer>();
        for (int i = 0; i < n; i++) {
            if (m.evacuationStep[i] < 0) {
                continue;
            }
            String id = exitIdOf(ctx, m, i);
            if (id == null) {
                continue;
            }
            Integer c = evacByExit.get(id);
            evacByExit.put(id, c == null ? 1 : c + 1);
            if (m.evacuationStep[i] >= step - win) {
                Integer rc = recentByExit.get(id);
                recentByExit.put(id, rc == null ? 1 : rc + 1);
            }
        }
        List<ScenarioConfig.Exit> cfgExits = ctx.config.exits == null
                ? Collections.<ScenarioConfig.Exit>emptyList() : ctx.config.exits;
        List<StateDigest.ExitStat> exitStats = new ArrayList<StateDigest.ExitStat>();
        for (int j = 0; j < cfgExits.size(); j++) {
            ScenarioConfig.Exit ex = cfgExits.get(j);
            int assigned = 0;
            for (int i = 0; i < n; i++) {
                if (m.evacuationStep[i] < 0 && !m.incapacitated[i] && m.chosenExit[i] == j) {
                    assigned++;
                }
            }
            Integer ev = evacByExit.get(ex.exitId);
            Integer rf = recentByExit.get(ex.exitId);
            exitStats.add(new StateDigest.ExitStat(ex.exitId, j, ex.width,
                    assigned, ev == null ? 0 : ev, (rf == null ? 0 : rf) / winSeconds));
        }

        // ---- 当前拥堵（在场者占用的 cell 分布） ----
        int maxOcc = 0;
        int crowded = 0;
        List<StateDigest.HotCell> hot = new ArrayList<StateDigest.HotCell>();
        if (n > 0 && ctx.grid != null && ctx.grid.size() > 0) {
            int[] occ = new int[ctx.grid.size()];
            for (int i = 0; i < n; i++) {
                if (m.evacuationStep[i] >= 0 || m.incapacitated[i]) {
                    continue;
                }
                int c = m.cellIndex[i];
                if (c >= 0 && c < occ.length) {
                    occ[c]++;
                }
            }
            List<Integer> candidates = new ArrayList<Integer>();
            for (int c = 0; c < occ.length; c++) {
                int k = occ[c];
                if (k > maxOcc) {
                    maxOcc = k;
                }
                if (k >= StateDigest.CROWDED_CELL_THRESHOLD) {
                    crowded++;
                }
                if (k >= 2) {
                    candidates.add(c);
                }
            }
            final int[] occRef = occ;
            Collections.sort(candidates, new Comparator<Integer>() {
                @Override
                public int compare(Integer a, Integer b) {
                    int byCount = occRef[b] - occRef[a];
                    return byCount != 0 ? byCount : a - b;
                }
            });
            for (int k = 0; k < candidates.size() && k < HOT_CELL_LIMIT; k++) {
                int c = candidates.get(k);
                hot.add(new StateDigest.HotCell(ctx.grid.ix(c), ctx.grid.iy(c), occ[c]));
            }
        }

        // ---- 干预状态 ----
        double rescueTime = -1.0;
        String moduleId = "";
        if (ctx.agentModule != null) {
            try {
                rescueTime = ctx.agentModule.rescueArrivalTime();
                moduleId = ctx.agentModule.id();
            } catch (RuntimeException ignored) {
                // 模块查询失败不阻断取样
            }
        }
        StateDigest.Interventions iv = new StateDigest.Interventions(
                ctx.guidanceExit, ctx.guidanceExit2, ctx.guidanceQuota, ctx.guidanceStep,
                ctx.orderHoldSteps, ctx.orderHoldScope, ctx.orderHoldPeriod, ctx.orderHoldStagger,
                ctx.orderHoldStep, rescueTime);

        return new StateDigest(step, ctx.time, dt, ctx.terminated, moduleId,
                n, active, evacuated, incapacitated, stuck, avgWaiting, reroutes,
                mean, p50, p90, max,
                exitStats, win, ctx.grid == null ? 0 : ctx.grid.countActiveExits(),
                ctx.exitCountInitial, ctx.exitSetVersion,
                maxOcc, crowded, hot, iv, trends == null ? StateDigest.Trends.NONE : trends, events);
    }

    private static MetricSnapshot snapshot(SimContext ctx) {
        if (ctx.agentModule == null) {
            return null;
        }
        try {
            return ctx.agentModule.metricSnapshot();
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** 疏散所在出口 id：优先按最终 cell 的出口归属，其次 chosenExit（与 {@code MetricsCollector.exitIdOf} 同规则）。 */
    private static String exitIdOf(SimContext ctx, MetricSnapshot m, int i) {
        int cell = m.cellIndex[i];
        if (cell >= 0 && ctx.grid != null) {
            String id = ctx.grid.exitIdAt(cell);
            if (id != null) {
                return id;
            }
        }
        short chosen = m.chosenExit[i];
        if (chosen >= 0 && ctx.config.exits != null && chosen < ctx.config.exits.size()) {
            return ctx.config.exits.get(chosen).exitId;
        }
        return null;
    }

    private static double quantile(double[] sorted, double q) {
        int idx = (int) Math.round(q * (sorted.length - 1));
        if (idx < 0) {
            return sorted[0];
        }
        if (idx >= sorted.length) {
            return sorted[sorted.length - 1];
        }
        return sorted[idx];
    }
}