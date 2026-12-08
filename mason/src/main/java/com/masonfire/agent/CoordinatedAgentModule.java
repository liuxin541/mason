package com.masonfire.agent;

import com.masonfire.config.ConfigException;
import com.masonfire.config.SimException;
import com.masonfire.core.SimContext;
import com.masonfire.grid.Grid2D;

/**
 * 协同疏散模块（{@code moduleId = "coordinated"}）：在默认行为之上加入「出口信息传播」。
 *
 * <p><b>为什么放在模块层</b>：{@code agents.moduleId} 在场景配置中是自由字符串（非枚举），
 * 因此新增模块不需要改动任何冻结契约（配置 schema / 输出 schema / 事件类型 / 指标字典均不变），
 * 输出结构与默认模块完全一致，只是决策过程多了集体信息这一层。
 *
 * <p><b>行为模型</b>（每步在默认模块「感知→决策→移动」的决策段之后执行）：
 * <ol>
 *   <li><b>直接发现</b>：若默认评分给出的出口路径代价不超过 {@link #discoverPathCells}
 *       （约等于「在同一房间内看得见门」），记为该 agent 的「已知出口」；</li>
 *   <li><b>社会传播</b>：以 agent 所在 cell 为中心、切比雪夫半径 {@link #shareRadiusCells} 内，
 *       统计邻居（上一步已知道出口者）的出口票数，取票数最高者作为候选；同一代只读上一步快照，
 *       保证「一步一代」不被遍历顺序污染（确定性）；</li>
 *   <li><b>信任采纳</b>：对已知道出口的 agent，用 {@link ExitChooser#choose(FlowFieldSet, int, int, double)}
 *       把该出口作为偏好，容忍阈值 {@code trustMargin}；偏好出口评分明显更差（例如被烟气阻断、
 *       绕行过远或路径拥堵更重）时自动退回完整 F/S/C 评分，避免盲从致险；</li>
 *   <li><b>救援队引导优先</b>：处于救援引导期内的 agent 不做覆写（AC-15-05 优先级不变）。</li>
 * </ol>
 *
 * <p><b>可观测性</b>：不新增任何输出字段；效应通过既有指标体现——疏散完成步数、每出口人数分布、
 * {@code reroute_count}、{@code congestion_density} 峰值等。{@link #knownCount()} 与
 * {@link #averageLearningStep()} 供测试与实验脚本读取（不进入 output.json）。
 *
 * <p><b>参数</b>：为不改动冻结的 {@code behavior} 配置块，三个参数暂时内置为常量，
 * 并允许 {@code -Dmason.coordinated.*} 覆盖以便做敏感性分析；V1.1 若要把它们正式配置化，
 * 需走 schema 升版流程。
 */
public class CoordinatedAgentModule extends DefaultAgentModule {

    public static final String ID = "coordinated";
    public static final String VERSION = "0.4.0";

    /** 「看得见门」的路径代价上限（cell 数，≈ 3m）。init 期从系统属性读取，便于同进程内逐次加载调参。 */
    private int discoverPathCells = 6;
    /** 信息传播半径（切比雪夫距离，cell）。项目 grid 单元 0.5m ⇒ 4 cell ≈ 2m。 */
    private int shareRadiusCells = 4;
    /** 信任阈值（归一化评分单位）：偏好出口评分不高于最优 + margin 时采纳。 */
    private double trustMargin = 0.30;

    private short[] knownExit;
    private short[] knownPrev;
    private int[] learnStep;
    /** cell → 该 cell 上活动 agent 链表头（-1 空）。 */
    private int[] headCell;
    private int[] nextAgent;
    /** 出口票数暂存（按出口序号）+ 本次被写过的位置，O(票数) 复位。 */
    private int[] votes;
    private int[] votesTouched;
    private int seenExitVersion = Integer.MIN_VALUE;

    @Override
    public String id() {
        return ID;
    }

    @Override
    public String version() {
        return VERSION;
    }

    @Override
    public void init(AgentModuleConfig cfg, SimContext ctx) throws ConfigException, SimException {
        super.init(cfg, ctx);
        // 参数在 init 期读取（而非 class-init 期），使 Web 端「应用参数并重载」能真正生效
        this.discoverPathCells = clamp(intProp("mason.coordinated.discoverCells", 6), 1, 64);
        this.shareRadiusCells = clamp(intProp("mason.coordinated.shareRadius", 4), 0, 32);
        this.trustMargin = clamp(doubleProp("mason.coordinated.trustMargin", 0.30), 0.0, 2.0);
        int n = records().count;
        this.knownExit = new short[n];
        this.knownPrev = new short[n];
        this.learnStep = new int[n];
        this.headCell = new int[ctx.grid.size()];
        this.nextAgent = new int[n];
        for (int i = 0; i < n; i++) {
            knownExit[i] = -1;
            knownPrev[i] = -1;
            learnStep[i] = -1;
        }
        this.seenExitVersion = ctx.exitSetVersion;
    }

    @Override
    public void step(SimContext ctx, double dt) throws SimException {
        // 出口集合变化（窗户破拆 / 预设关闭）会让出口序号语义漂移：清空知识重新发现
        if (ctx.exitSetVersion != seenExitVersion) {
            seenExitVersion = ctx.exitSetVersion;
            for (int i = 0; i < knownExit.length; i++) {
                knownExit[i] = -1;
                knownPrev[i] = -1;
                learnStep[i] = -1;
            }
        }
        super.step(ctx, dt);   // 默认 8 步流程，末尾回调 afterExitAssignment
    }

    @Override
    protected void afterExitAssignment(int step) {
        AgentRecords rec = records();
        FlowFieldSet set = flowFields();
        Grid2D g = gridView();
        if (rec == null || set == null || set.exitCount() == 0) {
            return;
        }
        int e = set.exitCount();
        if (votes == null || votes.length != e) {
            this.votes = new int[e];
            this.votesTouched = new int[e];
        }
        int nx = g.nx();
        int ny = g.ny();

        // 建 cell → agent 链表（O(活动 agent)），供邻居检索
        java.util.Arrays.fill(headCell, -1);
        for (int i = 0; i < rec.count; i++) {
            if (!rec.state(i).isActive()) continue;
            int c = rec.cellIndex[i];
            if (c < 0) continue;
            nextAgent[i] = headCell[c];
            headCell[c] = i;
        }

        System.arraycopy(knownExit, 0, knownPrev, 0, rec.count);

        for (int i = 0; i < rec.count; i++) {
            if (!rec.state(i).isActive()) continue;
            int cell = rec.cellIndex[i];
            if (cell < 0) continue;

            if (knownExit[i] < 0) {
                // 1) 直接发现：默认评分出口的路径代价足够短
                int chosen = rec.chosenExit[i];
                if (chosen >= 0 && chosen < e && set.field(chosen).isReachable(cell)
                        && set.field(chosen).costAt(cell) <= discoverPathCells) {
                    markKnown(i, chosen, step);
                } else {
                    // 2) 社会传播：邻居（上一步快照）投票
                    int voted = voteAround(cell, i, g, nx, ny, rec.count);
                    if (voted >= 0) {
                        markKnown(i, voted, step);
                    }
                }
            }
        }
    }

    /**
     * 3) 信任采纳：把已知出口作为「偏好」注入出口选择入口。
     *
     * <p>偏好只在评分不劣于最优 + {@code trustMargin} 时生效，否则自动退回 F/S/C 最优；
     * 由于选择发生在 {@code assignExits()} 内部，切换会被基类的 {@code reroute_count}
     * 正常计数一次，不存在「事后覆写被逐步覆盖」的重复计数。
     */
    @Override
    protected int preferredExitFor(int agent, int cell) {
        if (knownExit == null || agent < 0 || agent >= knownExit.length) {
            return -1;
        }
        int known = knownExit[agent];
        if (known < 0) {
            return -1;
        }
        // 4) 救援队引导期内不覆写（AC-15-05）
        int guideExit = rescue().guideExitFor(agent);
        if (guideExit >= 0 && guideExit < knownExit.length && guideExit == known) {
            return -1;
        }
        return known;
    }

    @Override
    protected double preferenceMargin() {
        return trustMargin;
    }

    /** 以 cell 为中心半径内统计邻居已知出口票数，返回票数最高者（并列取小序号）；无票返回 -1。 */
    private int voteAround(int cell, int self, Grid2D g, int nx, int ny, int agentCount) {
        int cx = g.ix(cell);
        int cy = g.iy(cell);
        int touched = 0;
        for (int dy = -shareRadiusCells; dy <= shareRadiusCells; dy++) {
            int y = cy + dy;
            if (y < 0 || y >= ny) continue;
            for (int dx = -shareRadiusCells; dx <= shareRadiusCells; dx++) {
                int x = cx + dx;
                if (x < 0 || x >= nx) continue;
                int nb = y * nx + x;
                for (int o = headCell[nb]; o >= 0; o = nextAgent[o]) {
                    if (o == self) continue;
                    int k = knownPrev[o];
                    if (k < 0) continue;
                    if (votes[k] == 0) {
                        votesTouched[touched++] = k;
                    }
                    votes[k]++;
                }
            }
        }
        int bestExit = -1;
        int bestVotes = 0;
        for (int t = 0; t < touched; t++) {
            int k = votesTouched[t];
            if (votes[k] > bestVotes) {
                bestVotes = votes[k];
                bestExit = k;
            }
            votes[k] = 0;   // 复位，供下一步复用
        }
        return bestExit;
    }

    private void markKnown(int agent, int exitIndex, int step) {
        knownExit[agent] = (short) exitIndex;
        learnStep[agent] = step;
    }

    /** 已获得出口信息的活动 agent 数（测试 / 实验脚本用，不进入 output.json）。 */
    public int knownCount() {
        if (knownExit == null) return 0;
        int n = 0;
        for (int i = 0; i < knownExit.length; i++) {
            if (knownExit[i] >= 0) n++;
        }
        return n;
    }

    /** 获知步号的算术平均（-1 表示尚无人获知）。 */
    public double averageLearningStep() {
        if (learnStep == null) return -1.0;
        long sum = 0;
        int n = 0;
        for (int v : learnStep) {
            if (v >= 0) {
                sum += v;
                n++;
            }
        }
        return n == 0 ? -1.0 : (double) sum / n;
    }

    /** 直接发现阈值（cell）：路径代价不超过它即视为「看得见门」。 */
    public int discoverPathCells() {
        return discoverPathCells;
    }

    /** 社会传播半径（切比雪夫，cell）。 */
    public int shareRadiusCells() {
        return shareRadiusCells;
    }

    /** 信任阈值（归一化评分单位）。 */
    public double trustMargin() {
        return trustMargin;
    }

    /**
     * Web 面板消费的运行期信息：三个可调参数 + 知识传播实时统计。
     *
     * <p>{@code known} 为已获知出口的活动 agent 数；{@code avgLearnStep} 为获知步号均值（-1 表示尚无人获知）。
     */
    @Override
    public java.util.Map<String, Object> moduleInfo() {
        java.util.Map<String, Object> m = new java.util.LinkedHashMap<String, Object>();
        m.put("discoverCells", discoverPathCells);
        m.put("shareRadius", shareRadiusCells);
        m.put("trustMargin", trustMargin);
        m.put("known", knownCount());
        m.put("avgLearnStep", Math.round(averageLearningStep() * 10.0) / 10.0);
        return m;
    }

    private static int clamp(int v, int lo, int hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    private static double clamp(double v, double lo, double hi) {
        if (Double.isNaN(v)) return lo;
        return v < lo ? lo : (v > hi ? hi : v);
    }

    private static int intProp(String key, int dflt) {
        return Integer.getInteger(key, dflt);
    }

    private static double doubleProp(String key, double dflt) {
        String v = System.getProperty(key);
        if (v == null) return dflt;
        try {
            return Double.parseDouble(v);
        } catch (NumberFormatException ex) {
            return dflt;
        }
    }
}

