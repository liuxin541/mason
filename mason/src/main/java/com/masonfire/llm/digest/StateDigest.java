package com.masonfire.llm.digest;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 局面摘要卡（V1.3）：某一仿真步上的**不可变**态势快照，供 LLM 分析师 / 指挥员读取。
 *
 * <p>设计约束：
 * <ul>
 *   <li>纯数据、无 LLM 依赖：可以在单测里直接断言字段，不需要网络；</li>
 *   <li>在步进线程上一次性拷贝构造，之后由旁路线程随意读取——不允许旁路线程直接读 {@code SimContext}；</li>
 *   <li>只含内核/输出契约里已定义的口径（与 PRD §9 指标字典同源），不发明新物理量；</li>
 *   <li>体积受控：{@link #toJsonString()} 控制在 1~2 KB 内，便于放进提示词。</li>
 * </ul>
 */
public final class StateDigest {

    public final int step;
    public final double time;
    public final double dt;
    public final boolean terminated;
    /** 当前智能体模块 id（如 default / perceived / coordinated）。 */
    public final String moduleId;

    // ---- 人口 ----
    public final int totalAgents;
    /** 仍在场且未失能（{@code evacuationStep<0 && !incapacitated}）。 */
    public final int active;
    public final int evacuated;
    public final int incapacitated;
    public final int stuck;
    /** 全员累计 waiting 步数 / 总人数（人均累计等待步数）。 */
    public final double avgWaitingSteps;
    public final int totalReroutes;

    // ---- 烟气暴露 ppm·s（全体 agent 的分位数） ----
    public final double exposureMean;
    public final double exposureP50;
    public final double exposureP90;
    public final double exposureMax;

    // ---- 出口 ----
    public final List<ExitStat> exits;
    /** 出口统计的流量窗口步数（{@link ExitStat#recentFlowPerSec} 的时间分母）。 */
    public final int flowWindowSteps;
    public final int activeExits;
    public final int initialExits;
    public final int exitSetVersion;

    // ---- 拥堵 ----
    public final int maxCellOccupancy;
    /** 当前占用 ≥ {@value #CROWDED_CELL_THRESHOLD} 人的 cell 数。 */
    public final int crowdedCells;
    public final List<HotCell> hotCells;

    public final Interventions interventions;
    public final Trends trends;
    public final List<Event> events;

    /** 「拥挤 cell」阈值：占用 ≥ 3 人。 */
    public static final int CROWDED_CELL_THRESHOLD = 3;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    public StateDigest(int step, double time, double dt, boolean terminated, String moduleId,
                       int totalAgents, int active, int evacuated, int incapacitated, int stuck,
                       double avgWaitingSteps, int totalReroutes,
                       double exposureMean, double exposureP50, double exposureP90, double exposureMax,
                       List<ExitStat> exits, int flowWindowSteps, int activeExits, int initialExits, int exitSetVersion,
                       int maxCellOccupancy, int crowdedCells, List<HotCell> hotCells,
                       Interventions interventions, Trends trends, List<Event> events) {
        this.step = step;
        this.time = time;
        this.dt = dt;
        this.terminated = terminated;
        this.moduleId = moduleId == null ? "" : moduleId;
        this.totalAgents = totalAgents;
        this.active = active;
        this.evacuated = evacuated;
        this.incapacitated = incapacitated;
        this.stuck = stuck;
        this.avgWaitingSteps = avgWaitingSteps;
        this.totalReroutes = totalReroutes;
        this.exposureMean = exposureMean;
        this.exposureP50 = exposureP50;
        this.exposureP90 = exposureP90;
        this.exposureMax = exposureMax;
        this.exits = Collections.unmodifiableList(new ArrayList<ExitStat>(exits));
        this.flowWindowSteps = flowWindowSteps;
        this.activeExits = activeExits;
        this.initialExits = initialExits;
        this.exitSetVersion = exitSetVersion;
        this.maxCellOccupancy = maxCellOccupancy;
        this.crowdedCells = crowdedCells;
        this.hotCells = Collections.unmodifiableList(new ArrayList<HotCell>(hotCells));
        this.interventions = interventions;
        this.trends = trends;
        this.events = Collections.unmodifiableList(new ArrayList<Event>(events));
    }

    /** 返回一份带趋势的副本。 */
    public StateDigest withTrends(Trends t) {
        return new StateDigest(step, time, dt, terminated, moduleId, totalAgents, active, evacuated,
                incapacitated, stuck, avgWaitingSteps, totalReroutes, exposureMean, exposureP50, exposureP90,
                exposureMax, exits, flowWindowSteps, activeExits, initialExits, exitSetVersion,
                maxCellOccupancy, crowdedCells, hotCells, interventions, t, events);
    }

    /** 返回一份带最近事件表的副本。 */
    public StateDigest withEvents(List<Event> evs) {
        return new StateDigest(step, time, dt, terminated, moduleId, totalAgents, active, evacuated,
                incapacitated, stuck, avgWaitingSteps, totalReroutes, exposureMean, exposureP50, exposureP90,
                exposureMax, exits, flowWindowSteps, activeExits, initialExits, exitSetVersion,
                maxCellOccupancy, crowdedCells, hotCells, interventions, trends, evs);
    }

    /** 单个出口的态势。 */
    public static final class ExitStat {
        public final String id;
        /** 配置里 exits[] 的下标（干预指令用这个序号）。 */
        public final int index;
        public final double width;
        /** 当前选了该出口且仍在场的人数。 */
        public final int assignedActive;
        /** 累计从该出口疏散的人数。 */
        public final int evacuated;
        /** 最近 {@code flowWindowSteps} 步内从该出口通过的人数 / 窗口秒数（人/s）。 */
        public final double recentFlowPerSec;

        public ExitStat(String id, int index, double width, int assignedActive, int evacuated, double recentFlowPerSec) {
            this.id = id == null ? "" : id;
            this.index = index;
            this.width = width;
            this.assignedActive = assignedActive;
            this.evacuated = evacuated;
            this.recentFlowPerSec = recentFlowPerSec;
        }
    }

    /** 拥堵热点 cell。 */
    public static final class HotCell {
        public final int x;
        public final int y;
        public final int count;

        public HotCell(int x, int y, int count) {
            this.x = x;
            this.y = y;
            this.count = count;
        }
    }

    /** 当前生效的人工干预/设施状态。 */
    public static final class Interventions {
        public final int guidanceExit;
        public final int guidanceExit2;
        public final double guidanceQuota;
        public final int guidanceStep;
        public final int orderHoldSteps;
        public final int orderHoldScope;
        public final int orderHoldPeriod;
        public final int orderHoldStagger;
        public final int orderHoldStep;
        public final double rescueArrivalTime;

        public Interventions(int guidanceExit, int guidanceExit2, double guidanceQuota, int guidanceStep,
                             int orderHoldSteps, int orderHoldScope, int orderHoldPeriod, int orderHoldStagger,
                             int orderHoldStep, double rescueArrivalTime) {
            this.guidanceExit = guidanceExit;
            this.guidanceExit2 = guidanceExit2;
            this.guidanceQuota = guidanceQuota;
            this.guidanceStep = guidanceStep;
            this.orderHoldSteps = orderHoldSteps;
            this.orderHoldScope = orderHoldScope;
            this.orderHoldPeriod = orderHoldPeriod;
            this.orderHoldStagger = orderHoldStagger;
            this.orderHoldStep = orderHoldStep;
            this.rescueArrivalTime = rescueArrivalTime;
        }
    }

    /** 相对 {@link #windowSteps} 步之前的变化量。 */
    public static final class Trends {
        public final int windowSteps;
        public final int evacuatedDelta;
        public final int incapacitatedDelta;
        public final int stuckDelta;
        public final int rerouteDelta;

        public Trends(int windowSteps, int evacuatedDelta, int incapacitatedDelta, int stuckDelta, int rerouteDelta) {
            this.windowSteps = windowSteps;
            this.evacuatedDelta = evacuatedDelta;
            this.incapacitatedDelta = incapacitatedDelta;
            this.stuckDelta = stuckDelta;
            this.rerouteDelta = rerouteDelta;
        }

        public static final Trends NONE = new Trends(0, 0, 0, 0, 0);
    }

    /** 采集器合成的离散事件（与 runDir 事件口径一致，做压缩摘要用）。 */
    public static final class Event {
        public final int step;
        public final String type;
        public final String detail;

        public Event(int step, String type, String detail) {
            this.step = step;
            this.type = type;
            this.detail = detail == null ? "" : detail;
        }

        @Override
        public String toString() {
            return "@" + step + " " + type + " " + detail;
        }
    }

    // ============================================================
    // JSON
    // ============================================================

    public ObjectNode toJson() {
        ObjectNode root = MAPPER.createObjectNode();
        root.put("step", step);
        root.put("time", r3(time));
        root.put("dt", dt);
        root.put("terminated", terminated);
        root.put("module", moduleId);

        ObjectNode pop = root.putObject("population");
        pop.put("total", totalAgents);
        pop.put("active", active);
        pop.put("evacuated", evacuated);
        pop.put("incapacitated", incapacitated);
        pop.put("stuck", stuck);
        pop.put("avgWaitingSteps", r2(avgWaitingSteps));
        pop.put("totalReroutes", totalReroutes);

        ObjectNode exp = root.putObject("smokeExposure");
        exp.put("mean", r2(exposureMean));
        exp.put("p50", r2(exposureP50));
        exp.put("p90", r2(exposureP90));
        exp.put("max", r2(exposureMax));

        ArrayNode exArr = root.putArray("exits");
        for (ExitStat e : exits) {
            ObjectNode en = exArr.addObject();
            en.put("id", e.id);
            en.put("index", e.index);
            en.put("width", r2(e.width));
            en.put("assignedActive", e.assignedActive);
            en.put("evacuated", e.evacuated);
            en.put("recentFlowPerSec", r2(e.recentFlowPerSec));
        }
        root.put("flowWindowSteps", flowWindowSteps);
        root.put("activeExits", activeExits);
        root.put("initialExits", initialExits);
        root.put("exitSetVersion", exitSetVersion);

        ObjectNode cg = root.putObject("congestion");
        cg.put("maxCellOccupancy", maxCellOccupancy);
        cg.put("crowdedCells", crowdedCells);
        ArrayNode hot = cg.putArray("hotCells");
        for (HotCell h : hotCells) {
            ObjectNode hn = hot.addObject();
            hn.put("x", h.x);
            hn.put("y", h.y);
            hn.put("count", h.count);
        }

        ObjectNode iv = root.putObject("interventions");
        iv.put("guidanceExit", interventions.guidanceExit);
        iv.put("guidanceExit2", interventions.guidanceExit2);
        iv.put("guidanceQuota", r2(interventions.guidanceQuota));
        iv.put("guidanceStep", interventions.guidanceStep);
        iv.put("orderHoldSteps", interventions.orderHoldSteps);
        iv.put("orderHoldScope", interventions.orderHoldScope);
        iv.put("orderHoldPeriod", interventions.orderHoldPeriod);
        iv.put("orderHoldStagger", interventions.orderHoldStagger);
        iv.put("orderHoldStep", interventions.orderHoldStep);
        iv.put("rescueArrivalTime", r2(interventions.rescueArrivalTime));

        ObjectNode tr = root.putObject("trends");
        tr.put("windowSteps", trends.windowSteps);
        tr.put("evacuatedDelta", trends.evacuatedDelta);
        tr.put("incapacitatedDelta", trends.incapacitatedDelta);
        tr.put("stuckDelta", trends.stuckDelta);
        tr.put("rerouteDelta", trends.rerouteDelta);

        ArrayNode evArr = root.putArray("events");
        for (Event ev : events) {
            ObjectNode en = evArr.addObject();
            en.put("step", ev.step);
            en.put("type", ev.type);
            en.put("detail", ev.detail);
        }
        return root;
    }

    public String toJsonString() {
        try {
            return MAPPER.writeValueAsString(toJson());
        } catch (Exception e) {
            return "{}";
        }
    }

    private static double r2(double v) {
        return round(v, 100.0);
    }

    private static double r3(double v) {
        return round(v, 1000.0);
    }

    private static double round(double v, double scale) {
        if (Double.isNaN(v) || Double.isInfinite(v)) {
            return 0.0;
        }
        return Math.round(v * scale) / scale;
    }
}