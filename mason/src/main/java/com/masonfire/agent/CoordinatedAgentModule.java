package com.masonfire.agent;

import com.masonfire.spi.AgentModuleConfig;

import com.masonfire.field.FlowFieldSet;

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
    public static final String VERSION = "0.5.0";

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
    /** 累计「因指挥广播改写知识」的人次（同一 agent 改一次算一次），供面板与实验脚本读取。 */
    private long guidanceAdopted;
    /** 已注入过的广播版本（同一指令只注入一次，避免每步强制导致振荡）。 */
    private int seenGuidanceVersion = -1;
    /** 当前生效的广播出口（-1 无）；用于「被否决后不再重试」的判定。 */
    private int guidanceExitActive = -1;
    /** 当前生效的分流出口（-1 = 不分流），与主出口按 quota 分配到不同的人。 */
    private int guidanceExit2Active = -1;
    /** 当前生效的分流比例（去主出口的人占比）。 */
    private double guidanceQuotaActive = 1.0;
    /** 每个 agent 本轮的广播目标（-1 = 没被通知）。分流时同一位置的人可能拿到不同的门。 */
    private int[] guidanceTarget;
    /** 因信任阈值不足而放弃广播出口的人次。 */
    private long guidanceRejected;
    private int seenExitVersion = Integer.MIN_VALUE;
    /** 最近一次 init 的上下文：基类钩子 {@code afterExitAssignment(int)} 不带 ctx，写事件得靠它。 */
    private SimContext ctxRef;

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
        this.ctxRef = ctx;
    }

    @Override
    public void step(SimContext ctx, double dt) throws SimException {
        // 指挥广播：指挥员宣布的出口按「高权威度信息」直接写入全员知识。
        // 只是"知道了"，真要不要走由 preferredExitFor + preferenceMargin(=trustMargin) 把关——
        // 广播出口明显更差时 agent 仍走自己的 F/S/C 判断，不盲从。
        applyGuidance(ctx);
        // 出口集合变化（窗户破拆 / 预设关闭）会让出口序号语义漂移：清空知识重新发现
        if (ctx.exitSetVersion != seenExitVersion) {
            seenExitVersion = ctx.exitSetVersion;
            int cleared = 0;
            for (int i = 0; i < knownExit.length; i++) {
                if (guidanceExitActive >= 0 && knownExit[i] == guidanceExitActive) {
                    cleared++;
                }
                knownExit[i] = -1;
                knownPrev[i] = -1;
                learnStep[i] = -1;
            }
            // ★ 显式记账：封堵/破拆会让"已知出口"整体失忆，广播内容随之失效。
            //   不写这条事件的话，外部只能看到 guidedKnown 从 N 突然掉到 0，无法判断是
            //   "被否决"还是"出口集合变了"，实验复盘时没法归因。
            //   事件类型沿用 {@code agent_reroute}（output-spec 的 eventType 是封闭枚举，
            //   新增类型要走 spec 升版），用 reason 区分语义。
            if (cleared > 0) {
                java.util.Map<String, Object> extras = new java.util.LinkedHashMap<String, Object>();
                extras.put("reason", "guidance_invalidated");
                extras.put("cause", "exit_set_changed");
                extras.put("exit", guidanceExitActive);
                extras.put("clearedAgents", cleared);
                extras.put("exitSetVersion", ctx.exitSetVersion);
                emitEvent("agent_reroute", ctx.step, extras);
            }
        }
        super.step(ctx, dt);   // 默认 8 步流程，末尾回调 afterExitAssignment
    }

    /**
     * 把当前广播出口写入所有活动 agent 的知识。
     *
     * <p><b>只在"新指令"时注入一次</b>（比对 {@link SimContext#guidanceVersion}）：广播是信息，
     * 不是每步强制的方向盘。若每步都覆写，agent 会被"指挥偏好"和"现场更优出口"来回拉扯，
     * 在瓶颈处形成无意义振荡；一次性注入后，是否真的走仍由信任阈值在决策层把关。
     */
    private void applyGuidance(SimContext ctx) {
        int g = ctx.guidanceExit;
        if (g < 0) {
            guidanceExitActive = -1;                 // 撤销后不再做否决判定
            guidanceExit2Active = -1;
            guidanceTarget = null;
            return;
        }
        if (knownExit == null) {
            return;
        }
        if (ctx.guidanceVersion == seenGuidanceVersion) {
            return;                                  // 同一条指令，不重复注入
        }
        AgentRecords rec = records();
        FlowFieldSet set = flowFields();
        if (rec == null || set == null || g >= set.exitCount()) {
            return;
        }
        seenGuidanceVersion = ctx.guidanceVersion;
        guidanceExitActive = g;
        int g2 = ctx.guidanceExit2;
        if (g2 < 0 || g2 >= set.exitCount() || g2 == g) {
            g2 = -1;
        }
        guidanceExit2Active = g2;
        guidanceQuotaActive = g2 >= 0 ? ctx.guidanceQuota : 1.0;
        if (guidanceTarget == null || guidanceTarget.length < rec.count) {
            guidanceTarget = new int[rec.count];
        }
        int adoptedNow = 0;
        for (int i = 0; i < rec.count; i++) {
            int target = g;
            if (g2 >= 0 && scatter01(i) >= guidanceQuotaActive) {
                target = g2;
            }
            guidanceTarget[i] = target;
            if (!rec.state(i).isActive()) continue;
            if (knownExit[i] != target) {
                knownExit[i] = (short) target;
                learnStep[i] = ctx.step;
                guidanceAdopted++;
                adoptedNow++;
            }
        }
        if (adoptedNow > 0) {
            java.util.Map<String, Object> extras = new java.util.LinkedHashMap<String, Object>();
            extras.put("reason", g2 >= 0 ? "guidance_split" : "guidance_adopted");
            extras.put("exit", g);
            if (g2 >= 0) {
                extras.put("exit2", g2);
                extras.put("quota", guidanceQuotaActive);
            }
            extras.put("agents", adoptedNow);
            extras.put("guidanceVersion", ctx.guidanceVersion);
            emitEvent("agent_reroute", ctx.step, extras);
        }
    }

    /**
     * 把 agent 序号散成 [0,1) 的确定性伪随机数（金分割散列）。
     *
     * <p>用它而不是 {@code i < quota*count}：{@code spawnMode=explicit} 的序号与 y 坐标同序，
     * 取前 N 个等于「只通知北边一半人」，会把「分流」和「只通知一部分」两件事搅在一起。
     */
    public static double scatter01(int i) {
        int h = i * 0x9E3779B1;
        h ^= (h >>> 16);
        h *= 0x85EBCA6B;
        h ^= (h >>> 13);
        int u = h & 0x7FFFFFFF;
        return (u % 100000) / 100000.0;
    }

    /**
     * 写一条实验事件（进 output.json 的 {@code events} 数组）。
     *
     * <p>模块层没有事件端口，只能借 {@code ctx.runWriter}；ctx 为空时静默跳过，
     * 保证「模块单独可测」不被输出层依赖绑死。
     */
    private void emitEvent(String type, int step, java.util.Map<String, Object> extras) {
        if (ctxRef == null || ctxRef.runWriter == null) {
            return;
        }
        ctxRef.runWriter.addEvent(type, step, ctxRef.time, extras);
    }

    @Override
    public boolean consumesGuidance() {
        return true;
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

        int rejectedThisStep = 0;
        for (int i = 0; i < rec.count; i++) {
            if (!rec.state(i).isActive()) continue;
            int cell = rec.cellIndex[i];
            if (cell < 0) continue;

            // 0) 指挥广播被否决后不再重试：若本步实际选的不是广播出口，
            //    说明信任阈值判定「广播出口明显更差」，此后按自己的判断走，
            //    否则每步都会"偏好→否决→再偏好"，在瓶颈处形成振荡（实测 reroute 90+ 次）
            int guideTarget = guidanceTargetFor(i);
            if (guideTarget >= 0 && knownExit[i] == guideTarget
                    && rec.chosenExit[i] != guideTarget) {
                knownExit[i] = -1;
                learnStep[i] = -1;
                guidanceRejected++;
                rejectedThisStep++;
                continue;
            }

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

        // ★ 否决也记账：信任阈值判定"广播出口明显更差"时，本步会有一批人撤回对广播的信任。
        //   聚合成一条按步事件（不逐人写，避免 90+ 次 reroute 刷爆 events.jsonl）。
        if (rejectedThisStep > 0) {
            java.util.Map<String, Object> extras = new java.util.LinkedHashMap<String, Object>();
            extras.put("reason", "guidance_rejected");
            extras.put("cause", "trust_margin");
            extras.put("exit", guidanceExitActive);
            extras.put("agents", rejectedThisStep);
            extras.put("trustMargin", trustMargin);
            emitEvent("agent_reroute", step, extras);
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

    /**
     * 单 agent 的认知等级，供前端「知识状态着色」：{@code -1} 未知、{@code 0} 已知出口、{@code 1} 已知被指挥的出口。
     *
     * <p>只读快照，不参与决策；未知 id 或未初始化一律返回 -1。
     */
    @Override
    public int knowledgeLevel(String agentId) {
        if (knownExit == null || agentId == null) {
            return -1;
        }
        int i = agentIndexOf(agentId);
        if (i < 0 || i >= knownExit.length || knownExit[i] < 0) {
            return -1;
        }
        return (guidanceTargetFor(i) >= 0 && knownExit[i] == guidanceTargetFor(i)) ? 1 : 0;
    }

    /**
     * 某个 agent 本轮被指定的出口（-1 = 没被通知）。
     *
     * <p>单出口指令时全体相同；分流指令时按 quota 散列分配，同一位置的人可能拿到不同的门——
     * 这正是「分头走」与「一起走」的区别所在。
     */
    protected int guidanceTargetFor(int agent) {
        if (guidanceExitActive < 0) {
            return -1;
        }
        if (guidanceExit2Active < 0 || guidanceTarget == null
                || agent < 0 || agent >= guidanceTarget.length) {
            return guidanceExitActive;
        }
        return guidanceTarget[agent];
    }

    /** 分流用的第二个出口（-1 = 不分流），供子类把两个口都纳入候选集合。 */
    protected int guidanceExit2Index() {
        return guidanceExit2Active;
    }

    /** 把 {@code agent-0007} 解析成 7；格式不符返回 -1（宁可不着色，也不猜）。 */
    private static int agentIndexOf(String agentId) {
        int dash = agentId.lastIndexOf('-');
        if (dash < 0 || dash == agentId.length() - 1) {
            return -1;
        }
        try {
            return Integer.parseInt(agentId.substring(dash + 1));
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /**
     * 某 agent 的「已知出口」（社会传播或指挥广播写入），{@code -1} 表示无。
     *
     * <p>给部分可观测子类做候选集合：知道某个出口存在，就应该能把它纳入比较，
     * 哪怕自己在墙后看不见——这正是信息传播的价值。
     */
    protected int knownExitOf(int agent) {
        if (knownExit == null || agent < 0 || agent >= knownExit.length) {
            return -1;
        }
        return knownExit[agent];
    }

    /** 当前生效的广播出口，{@code -1} 表示无；供子类判定候选集合与观测。 */
    protected int guidanceExitIndex() {
        return guidanceExitActive;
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

    /** 获知步号的算术平均（-1 表示尚无人获知）。 */    public double averageLearningStep() {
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
        java.util.Map<String, Object> m = new java.util.LinkedHashMap<String, Object>(super.moduleInfo());
        m.put("discoverCells", discoverPathCells);
        m.put("shareRadius", shareRadiusCells);
        m.put("trustMargin", trustMargin);
        m.put("known", knownCount());
        m.put("avgLearnStep", Math.round(averageLearningStep() * 10.0) / 10.0);
        m.put("guidanceAdopted", guidanceAdopted);
        m.put("guidanceRejected", guidanceRejected);
        m.put("consumesGuidance", true);
        return m;
    }

    /** 因指挥广播改写知识的人次（同一 agent 每次改写都计一次）。 */
    public long guidanceAdopted() {
        return guidanceAdopted;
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

