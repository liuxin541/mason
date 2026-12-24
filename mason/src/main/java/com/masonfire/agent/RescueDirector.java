package com.masonfire.agent;

import com.masonfire.field.FlowField;
import com.masonfire.field.FlowFieldSet;

import com.masonfire.config.ScenarioConfig;
import com.masonfire.core.SimContext;
import com.masonfire.grid.Grid2D;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * FR-15 救援队（最小确定性机制，PRD §6.3 FR-15）。
 *
 * <p>规则（全部确定性，不消耗随机数）：
 * <ol>
 *   <li><b>进入</b>：{@code simTime ≥ rescue.startTime} 时从 {@code rescue.entryCell} 生成，
 *       最多 {@code rescue.maxTeams} 队；entryCell 不可通行则顺延到首个可通行 cell；
 *       连续不可用累计 &gt; {@code rescue.spawnTimeoutSteps} → 记 {@code rescue_spawn_failed}，
 *       不再生成，仿真不中断（AC-15-06）。</li>
 *   <li><b>搜索</b>：每 {@code rescue.searchIntervalSteps} 步，在 manhattan 半径
 *       {@code rescue.searchRadius} 内统计 state ∈ {moving, waiting, stuck} 的普通 Agent 数，
 *       按「人数降序、cell (ix,iy) 字典序升序」选目标 cell（AC-15-04）。</li>
 *   <li><b>引导</b>：以目标 cell 代价最小的出口作为被引导 Agent 的指定出口，持续
 *       {@code rescue.guideDurationSteps} 步或直到该 Agent evacuated（AC-15-05）。
 *       只影响出口选择，不改写流场 cost 数组。</li>
 *   <li><b>移动</b>：优先沿同一全局流场（{@link FlowFieldSet}）的方向前进；当流场方向不缩短
 *       与目标的 manhattan 距离时，退化为 4 邻域局部判决（距离 → 流场 cost → 方向码）。
 *       全程 O(4)/队/步，不构建第二套寻路（PRD FR-15 规则 4）。
 *       连续 {@code spawnTimeoutSteps} 步无进展 → {@code rescue_unreachable}（AC-15-02）。</li>
 * </ol>
 *
 * <p>救援队不计入 {@code agents.count} 疏散统计，也不进入 {@code evac_completion_time}（AC-15-07）：
 * 它由本类独立持有，只在轨迹里以 {@code rescue-00xx} 出现。
 */
public final class RescueDirector {

    private static final int NONE = -1;

    private final Grid2D grid;
    private final ScenarioConfig.Rescue cfg;
    private final AgentRecords civilians;
    private final int maxTeams;

    private final int[] teamCell;
    private final int[] teamTarget;
    private final int[] teamExit;
    private final double[] teamArrivalTime;
    private final boolean[] teamSpawned;

    private final int[] guideExit;
    private final int[] guideUntilStep;

    /** 无进展步数（manhattan 距离未下降）与不可达标记（AC-15-02）。 */
    private final int[] noProgressSteps;
    private final boolean[] unreachable;

    private static final int[] DIRS = {0, 2, 4, 6};

    private int waitedSteps;
    private boolean spawnFailed;
    private boolean spawned;
    /** 本步使用的流场（搜索/引导/移动共用，避免重复传参）。 */
    private FlowFieldSet cachedFields;

    public RescueDirector(Grid2D grid, ScenarioConfig.Rescue cfg, AgentRecords civilians) {
        this.grid = grid;
        this.cfg = cfg;
        this.civilians = civilians;
        this.maxTeams = (cfg == null || cfg.maxTeams < 0) ? 0 : cfg.maxTeams;
        this.teamCell = new int[maxTeams];
        this.teamTarget = new int[maxTeams];
        this.teamExit = new int[maxTeams];
        this.teamArrivalTime = new double[maxTeams];
        this.teamSpawned = new boolean[maxTeams];
        this.guideExit = new int[civilians.count];
        this.guideUntilStep = new int[civilians.count];
        this.noProgressSteps = new int[maxTeams];
        this.unreachable = new boolean[maxTeams];
        for (int t = 0; t < maxTeams; t++) {
            teamCell[t] = NONE;
            teamTarget[t] = NONE;
            teamExit[t] = NONE;
            teamArrivalTime[t] = -1.0;
        }
        for (int i = 0; i < civilians.count; i++) {
            guideExit[i] = NONE;
            guideUntilStep[i] = NONE;
        }
    }

    public boolean enabled() {
        return maxTeams > 0;
    }

    public int teamCount() {
        return maxTeams;
    }

    public boolean isSpawned(int t) {
        return t >= 0 && t < maxTeams && teamSpawned[t];
    }

    public int cellOf(int t) {
        return t >= 0 && t < maxTeams ? teamCell[t] : NONE;
    }

    public boolean hasArrived(int t) {
        return t >= 0 && t < maxTeams && teamArrivalTime[t] >= 0;
    }

    /** 首次到达时间（s）；无到达返回 -1。用于 {@code rescue_arrival_time} 指标。 */
    public double firstArrivalTime() {
        double best = -1.0;
        for (int t = 0; t < maxTeams; t++) {
            if (teamArrivalTime[t] >= 0 && (best < 0 || teamArrivalTime[t] < best)) {
                best = teamArrivalTime[t];
            }
        }
        return best;
    }

    /** 被引导 Agent 的指定出口（流场索引）；-1 表示未被引导。 */
    public int guideExitFor(int agent) {
        if (agent < 0 || agent >= civilians.count) {
            return NONE;
        }
        return guideExit[agent];
    }

    /** 引导生效到哪一步（含）；-1 表示无引导。 */
    public int guideUntilStepFor(int agent) {
        if (agent < 0 || agent >= civilians.count) {
            return NONE;
        }
        return guideUntilStep[agent];
    }

    public boolean spawnFailed() {
        return spawnFailed;
    }

    /** 每步推进：进入 → 搜索 → 移动。 */
    public void step(SimContext ctx, int step, double time, FlowFieldSet fields) {
        if (!enabled()) {
            return;
        }
        this.cachedFields = fields;
        spawnIfDue(ctx, step, time);
        if (spawned && cfg.searchIntervalSteps > 0 && step % cfg.searchIntervalSteps == 0) {
            search(ctx, step);
        }
        move(ctx, step, time, fields);
    }

    private void spawnIfDue(SimContext ctx, int step, double time) {
        if (spawned || spawnFailed || time + 1e-12 < cfg.startTime) {
            return;
        }
        if (cfg.entryCell == null || cfg.entryCell.length != 2) {
            markSpawnFailed(ctx, step, time, "entryCell missing");
            return;
        }
        int cell = firstPassableFrom(ctx.grid.index(cfg.entryCell[0], cfg.entryCell[1]));
        if (cell < 0) {
            waitedSteps++;
            if (waitedSteps > cfg.spawnTimeoutSteps) {
                markSpawnFailed(ctx, step, time, "entryCell blocked beyond spawnTimeoutSteps");
            }
            return;
        }
        for (int t = 0; t < maxTeams; t++) {
            teamCell[t] = cell;
            teamSpawned[t] = true;
        }
        spawned = true;
    }

    /** 从给定一维索引起按 cellIndex 升序找首个静态可通行 cell（PRD「顺延到首个可通行步」）。 */
    private int firstPassableFrom(int start) {
        for (int i = Math.max(0, start); i < grid.size(); i++) {
            if (grid.isStaticallyPassable(i)) {
                return i;
            }
        }
        return -1;
    }

    private void markSpawnFailed(SimContext ctx, int step, double time, String reason) {
        spawnFailed = true;
        Map<String, Object> extras = new LinkedHashMap<String, Object>();
        extras.put("reason", reason);
        extras.put("entryCell", new int[]{cfg.entryCell == null ? 0 : cfg.entryCell[0],
                cfg.entryCell == null ? 0 : cfg.entryCell[1]});
        ctx.runWriter.addEvent("rescue_spawn_failed", step, time, extras);
    }

    /** 搜索目标 cell：人数降序 → (ix, iy) 字典序升序；并为半径内 Agent 指定出口。 */
    private void search(SimContext ctx, int step) {
        int r = cfg.searchRadius;
        int[] count = new int[grid.size()];
        for (int i = 0; i < civilians.count; i++) {
            if (!civilians.state(i).isActive()) {
                continue;
            }
            int c = civilians.cellIndex[i];
            if (c >= 0) {
                count[c]++;
            }
        }
        int bestCell = NONE;
        int bestCount = 0;
        for (int c = 0; c < count.length; c++) {
            if (count[c] == 0) {
                continue;
            }
            int cx = grid.ix(c);
            int cy = grid.iy(c);
            boolean inRadiusAny = false;
            for (int t = 0; t < maxTeams; t++) {
                if (!teamSpawned[t] || teamCell[t] == NONE) {
                    continue;
                }
                if (Math.abs(grid.ix(teamCell[t]) - cx) + Math.abs(grid.iy(teamCell[t]) - cy) <= r) {
                    inRadiusAny = true;
                    break;
                }
            }
            if (!inRadiusAny) {
                continue;
            }
            if (bestCell == NONE || count[c] > bestCount
                    || (count[c] == bestCount && lexLess(c, bestCell))) {
                bestCell = c;
                bestCount = count[c];
            }
        }
        if (bestCell == NONE) {
            return;
        }
        for (int t = 0; t < maxTeams; t++) {
            if (teamSpawned[t] && !hasArrived(t)) {
                teamTarget[t] = bestCell;
                teamExit[t] = minCostExit(bestCell);
            }
        }
        // 引导：目标 cell 半径内的可行动 Agent 指定该出口
        int guideExitIdx = minCostExit(bestCell);
        if (guideExitIdx < 0) {
            return;
        }
        int bx = grid.ix(bestCell);
        int by = grid.iy(bestCell);
        for (int i = 0; i < civilians.count; i++) {
            if (!civilians.state(i).isActive()) {
                continue;
            }
            int c = civilians.cellIndex[i];
            if (c < 0) {
                continue;
            }
            if (Math.abs(grid.ix(c) - bx) + Math.abs(grid.iy(c) - by) <= r) {
                guideExit[i] = guideExitIdx;
                guideUntilStep[i] = step + cfg.guideDurationSteps;
            }
        }
    }

    /** cell 字典序：先 ix 后 iy。 */
    private boolean lexLess(int a, int b) {
        int ax = grid.ix(a);
        int ay = grid.iy(a);
        int bx = grid.ix(b);
        int by = grid.iy(b);
        if (ax != bx) {
            return ax < bx;
        }
        return ay < by;
    }

    /** 目标 cell 上代价最小且可达的出口；无则 -1。 */
    private int minCostExit(int cell) {
        return cachedFields == null ? NONE : minCostExit(cachedFields, cell);
    }

    private static int minCostExit(FlowFieldSet fields, int cell) {
        int best = NONE;
        float bestCost = Float.MAX_VALUE;
        for (int x = 0; x < fields.exitCount(); x++) {
            float c = fields.field(x).costAt(cell);
            if (Float.isInfinite(c) || c >= Float.MAX_VALUE) {
                continue;
            }
            if (c < bestCost) {
                bestCost = c;
                best = x;
            }
        }
        return best;
    }

    private void move(SimContext ctx, int step, double time, FlowFieldSet fields) {
        this.cachedFields = fields;
        for (int t = 0; t < maxTeams; t++) {
            if (!teamSpawned[t] || hasArrived(t) || teamCell[t] == NONE || unreachable[t]) {
                continue;
            }
            if (teamTarget[t] == NONE) {
                continue;
            }
            if (teamCell[t] == teamTarget[t]) {
                teamArrivalTime[t] = time;
                Map<String, Object> extras = new LinkedHashMap<String, Object>();
                extras.put("agentId", agentId(t));
                extras.put("cell", new int[]{grid.ix(teamCell[t]), grid.iy(teamCell[t])});
                extras.put("arrivalTime", time);
                ctx.runWriter.addEvent("rescue_arrived", step, time, extras);
                continue;
            }
            int exit = teamExit[t] >= 0 && teamExit[t] < fields.exitCount() ? teamExit[t] : 0;
            int from = teamCell[t];
            int target = teamTarget[t];
            int distBefore = manhattan(from, target);
            // 优先取全局流场方向（PRD FR-15 规则 4：复用同一全局流场，不引入独立寻路）
            int dir = fields.field(exit).directionAt(from);
            int next = neighbour(from, dir);
            if (next < 0 || manhattan(next, target) >= distBefore) {
                next = bestLocalStep(fields.field(exit), from, target);
            }
            if (next < 0) {
                markUnreachable(ctx, step, time, t, "no passable neighbour");
                continue;
            }
            teamCell[t] = next;
            if (manhattan(next, target) < distBefore) {
                noProgressSteps[t] = 0;
            } else if (++noProgressSteps[t] > cfg.spawnTimeoutSteps) {
                markUnreachable(ctx, step, time, t, "no progress toward target");
            }
        }
    }

    /**
     * 4 邻域局部步进：先按 manhattan 距离降序，再以全局流场 cost（可达性）做 tie-break，
     * 最后按方向码升序。只做 O(4) 的局部判决，不构建第二套寻路。
     */
    private int bestLocalStep(FlowField field, int from, int target) {
        int fx = grid.ix(from);
        int fy = grid.iy(from);
        int best = NONE;
        int bestDist = Integer.MAX_VALUE;
        float bestCost = Float.MAX_VALUE;
        for (int d : DIRS) {
            int nx = fx + com.masonfire.grid.Direction.dx(d);
            int ny = fy + com.masonfire.grid.Direction.dy(d);
            if (!grid.inBounds(nx, ny)) {
                continue;
            }
            int cand = grid.index(nx, ny);
            if (!grid.isPassable(cand)) {
                continue;
            }
            int dist = manhattan(cand, target);
            float cost = field.costAt(cand);
            boolean better;
            if (dist != bestDist) {
                better = dist < bestDist;
            } else if (cost != bestCost) {
                better = cost < bestCost;
            } else {
                better = best == NONE;
            }
            if (better) {
                best = cand;
                bestDist = dist;
                bestCost = cost;
            }
        }
        return best;
    }

    private int neighbour(int from, int dir) {
        if (dir < 0) {
            return NONE;
        }
        int nx = grid.ix(from) + com.masonfire.grid.Direction.dx(dir);
        int ny = grid.iy(from) + com.masonfire.grid.Direction.dy(dir);
        if (!grid.inBounds(nx, ny)) {
            return NONE;
        }
        int next = grid.index(nx, ny);
        return grid.isPassable(next) ? next : NONE;
    }

    private int manhattan(int a, int b) {
        return Math.abs(grid.ix(a) - grid.ix(b)) + Math.abs(grid.iy(a) - grid.iy(b));
    }

    /** AC-15-02：路径不可达 → 记失败事件（每队一次），仿真不中断。 */
    private void markUnreachable(SimContext ctx, int step, double time, int t, String reason) {
        unreachable[t] = true;
        Map<String, Object> extras = new LinkedHashMap<String, Object>();
        extras.put("agentId", agentId(t));
        extras.put("target", new int[]{grid.ix(teamTarget[t]), grid.iy(teamTarget[t])});
        extras.put("reason", reason);
        ctx.runWriter.addEvent("rescue_unreachable", step, time, extras);
    }

    public static String agentId(int t) {
        return String.format("rescue-%04d", t);
    }

    /** 是否该 agent 序号属于救援队（外部视图拼接用）。 */
    public boolean isTeamIndex(int idx) {
        return idx >= 0 && idx < maxTeams;
    }
}
