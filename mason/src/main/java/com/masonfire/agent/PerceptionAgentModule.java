package com.masonfire.agent;

import com.masonfire.config.ConfigException;
import com.masonfire.config.SimException;
import com.masonfire.core.SimContext;
import com.masonfire.grid.Grid2D;

/**
 * 非全知（部分可观测）疏散模块：{@code moduleId = "perception"}。
 *
 * <p><b>要解决的问题</b>：现有出口选择（{@link ExitChooser}）对每个 agent 都拿**全部**出口的
 * 全局流场代价做比较，包括它在墙后、在另一层、根本看不见的门——这是"上帝视角"。
 * 现实里人只看得到视线所及的门，其余靠喊话、跟随人流、试错。本模块把"能不能看见"
 * 补进决策：agent 只能在 {@link #candidateExitMask} 允许的出口里比 F/S/C。
 *
 * <p><b>感知模型</b>（每步、每个 agent、每个尚未看见的出口）：
 * <ol>
 *   <li><b>距离</b>：出口与 agent 的切比雪夫距离 ≤ {@code radiusCells}（默认 24 cell ≈ 12 m）；</li>
 *   <li><b>视线</b>：Bresenham 连线逐 cell 检查，遇 {@link Grid2D#IMPASSABLE} 即被墙挡住；</li>
 *   <li><b>烟遮蔽</b>：连线上任一 cell 的烟浓度 ≥ {@code smokeBlock}（默认 0.15）视为看不见
 *       （烟比墙更早让人失去方向，这也是"浓烟里找不到门"的机制来源）；</li>
 *   <li><b>记忆</b>：看见过就一直算"知道"（{@code sighted} 位图只增不减），与协同模块的
 *       "已知出口"语义一致；出口集合变化时按父类契约清空重学。</li>
 * </ol>
 *
 * <p><b>与协同层的关系</b>：继承 {@link CoordinatedAgentModule}，所以社会传播、指挥广播、
 * 信任阈值全部照旧生效；区别只在"候选集合"——广播一个自己看不见的门，现在**确实**能
 * 把人引过去（这正是广播价值的来源），而全知模型里这一步是免费的。
 *
 * <p><b>退化保护</b>：一个出口都没看见时不做"原地不动"，而是退回全局最优（{@code mask = -1}），
 * 同时按 agent·步计数 {@link #fallbackAgentSteps()}。不退化的话，起步阶段全员盲走会把
 * 场景跑死——这个计数就是"摸黑程度"的实验指标。
 *
 * <p><b>参数</b>（{@code -D} 覆盖，便于敏感性分析）：{@code mason.perception.radiusCells}、
 * {@code mason.perception.smokeBlock}。
 */
public class PerceptionAgentModule extends CoordinatedAgentModule {

    public static final String ID = "perception";
    public static final String VERSION = "0.1.0";

    /** 视觉半径（cell）。0.5 m/cell 下 8 cell = 4 m，约一个人在一个房间里的有效视野。 */
    private int radiusCells = 8;
    /** 视线被烟遮蔽的浓度阈值（0..1）。 */
    private double smokeBlock = 0.15;
    /** 是否算墙/烟遮挡。关掉只留半径门控，作消融对照（-Dmason.perception.occlusion=false）。 */
    private boolean occlusion = true;

    /** 每个 exit 的 cell 列表（init 期建一次）。 */
    private int[][] exitCells;
    /** agent → 已看见的出口位掩码。 */
    private int[] sighted;
    /** agent → 首次看见任一出口的步（-1 表示一直没看见）。 */
    private int[] firstSightStep;
    /** 累计"一个出口都没看见、退回全局最优"的 agent·步 数。 */
    private long fallbackAgentSteps;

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
        this.radiusCells = clamp(intProp("mason.perception.radiusCells", 8), 1, 256);
        this.smokeBlock = clamp(doubleProp("mason.perception.smokeBlock", 0.15), 0.0, 1.0);
        this.occlusion = !"false".equalsIgnoreCase(System.getProperty("mason.perception.occlusion", "true"));

        Grid2D g = gridView();
        int e = g.exitIds().size();
        this.exitCells = new int[e][];
        int[] cnt = new int[e];
        for (int i = 0; i < g.size(); i++) {
            short ei = g.exitIndexAt(i);
            if (ei >= 0 && ei < e) cnt[ei]++;
        }
        for (int i = 0; i < e; i++) {
            exitCells[i] = new int[cnt[i]];
            cnt[i] = 0;
        }
        for (int i = 0; i < g.size(); i++) {
            short ei = g.exitIndexAt(i);
            if (ei >= 0 && ei < e) exitCells[ei][cnt[ei]++] = i;
        }

        int n = records().count;
        this.sighted = new int[n];
        this.firstSightStep = new int[n];
        for (int i = 0; i < n; i++) {
            firstSightStep[i] = -1;
        }
    }

    @Override
    public void step(SimContext ctx, double dt) throws SimException {
        perceive(ctx);
        super.step(ctx, dt);
    }

    /**
     * 候选集合：已看见的出口 ∪ 指挥广播的出口。
     *
     * <p>没看见任何出口时返回 {@code -1}（不限制）并计数——这是"摸黑"退化，不是正常路径。
     */
    @Override
    protected int candidateExitMask(int agent, int cell) {
        if (sighted == null || agent < 0 || agent >= sighted.length) {
            return -1;
        }
        int mask = sighted[agent];
        // 社会传播/广播告诉你的出口，即使看不见也纳入候选——信息才是信息
        int known = knownExitOf(agent);
        if (known >= 0) {
            mask |= (1 << known);
        }
        int g = guidanceExitIndex();
        if (g >= 0) {
            mask |= (1 << g);
        }
        if (mask == 0) {
            fallbackAgentSteps++;
            return -1;
        }
        return mask;
    }

    // ------------------------------------------------------------------
    // 感知
    // ------------------------------------------------------------------

    private void perceive(SimContext ctx) {
        AgentRecords rec = records();
        FlowFieldSet set = flowFields();
        Grid2D g = gridView();
        if (rec == null || set == null || exitCells == null) {
            return;
        }
        double[] smoke = set.smokeSnapshot();
        int e = exitCells.length;
        int fullMask = (e >= 31) ? -1 : ((1 << e) - 1);
        for (int i = 0; i < rec.count; i++) {
            if (!rec.state(i).isActive()) continue;
            if (fullMask >= 0 && sighted[i] == fullMask) continue;   // 全都看见过，跳过
            int cell = rec.cellIndex[i];
            if (cell < 0) continue;
            int cx = g.ix(cell);
            int cy = g.iy(cell);
            for (int x = 0; x < e; x++) {
                if ((sighted[i] & (1 << x)) != 0) continue;
                if (visible(g, smoke, cx, cy, exitCells[x])) {
                    sighted[i] |= (1 << x);
                    if (firstSightStep[i] < 0) firstSightStep[i] = ctx.step;
                }
            }
        }
    }

    /** 出口是否可见：距离 + Bresenham 视线（墙 / 浓烟都算遮挡）。 */
    private boolean visible(Grid2D g, double[] smoke, int cx, int cy, int[] cells) {
        if (cells == null) return false;
        for (int k = 0; k < cells.length; k++) {
            int ec = cells[k];
            int ex = g.ix(ec);
            int ey = g.iy(ec);
            if (Math.abs(ex - cx) > radiusCells || Math.abs(ey - cy) > radiusCells) continue;
            if (lineClear(g, smoke, cx, cy, ex, ey)) return true;
        }
        return false;
    }

    /** 逐 cell 走线；终点（出口 cell）本身不参与遮挡判定。 */
    private boolean lineClear(Grid2D g, double[] smoke, int x0, int y0, int x1, int y1) {
        if (!occlusion) return true;   // 消融组：只留半径门控，用来证明差异来自感知本身
        int dx = Math.abs(x1 - x0);
        int dy = Math.abs(y1 - y0);
        int sx = x0 < x1 ? 1 : -1;
        int sy = y0 < y1 ? 1 : -1;
        int err = dx - dy;
        int x = x0;
        int y = y0;
        int guard = dx + dy + 2;
        while (guard-- > 0) {
            if (x == x1 && y == y1) {
                return true;
            }
            int e2 = 2 * err;
            if (e2 > -dy) {
                err -= dy;
                x += sx;
            }
            if (e2 < dx) {
                err += dx;
                y += sy;
            }
            if (!g.inBounds(x, y)) return false;
            int idx = g.index(x, y);
            if (x == x1 && y == y1) {
                return true;
            }
            if (g.cellTypeAt(idx) == Grid2D.IMPASSABLE) return false;
            // 阈值 0 表示"烟不遮挡"：否则 0 >= 0 会让所有 cell 都被判成烟遮蔽
            if (smokeBlock > 0.0 && smoke != null && idx < smoke.length && smoke[idx] >= smokeBlock) {
                return false;
            }
        }
        return false;
    }

    // ------------------------------------------------------------------
    // 观测（测试 / 实验脚本）
    // ------------------------------------------------------------------

    /**
     * 除父类的协同参数外，额外暴露"信息是怎么来的"三项：谁看见了、多久看见、
     * 有多少 agent·步是在完全摸黑下决策的。前端 / /components 可直接读。
     */
    @Override
    public java.util.Map<String, Object> moduleInfo() {
        java.util.Map<String, Object> m = new java.util.LinkedHashMap<String, Object>(super.moduleInfo());
        m.put("perceptionRadiusCells", radiusCells);
        m.put("perceptionSmokeBlock", smokeBlock);
        m.put("perceptionOcclusion", occlusion);
        m.put("sighted", sightedCount());
        m.put("avgFirstSightStep", Math.round(averageFirstSightStep() * 10.0) / 10.0);
        m.put("fallbackAgentSteps", fallbackAgentSteps);
        return m;
    }

    /** 至少看见过一个出口的 agent 数。 */
    public int sightedCount() {
        if (sighted == null) return 0;
        int c = 0;
        for (int m : sighted) {
            if (m != 0) c++;
        }
        return c;
    }

    /** 首次看见出口的平均步数（只统计看见过的 agent）；无人看见返回 -1。 */
    public double averageFirstSightStep() {
        if (firstSightStep == null) return -1;
        long sum = 0;
        int c = 0;
        for (int s : firstSightStep) {
            if (s >= 0) {
                sum += s;
                c++;
            }
        }
        return c == 0 ? -1 : (double) sum / c;
    }

    /** 累计「一个出口都没看见、退回全局最优」的 agent·步 数。 */
    public long fallbackAgentSteps() {
        return fallbackAgentSteps;
    }

    /** 单个 agent 已看见的出口位掩码（测试用）。 */
    public int sightedMask(int agent) {
        return (sighted == null || agent < 0 || agent >= sighted.length) ? 0 : sighted[agent];
    }

    // ------------------------------------------------------------------
    // 参数（父类的同名工具是 private static，子类各留一份）
    // ------------------------------------------------------------------

    private static int clamp(int v, int lo, int hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    private static double clamp(double v, double lo, double hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    private static int intProp(String key, int dflt) {
        try {
            String s = System.getProperty(key);
            return s == null || s.trim().isEmpty() ? dflt : Integer.parseInt(s.trim());
        } catch (RuntimeException e) {
            return dflt;
        }
    }

    private static double doubleProp(String key, double dflt) {
        try {
            String s = System.getProperty(key);
            return s == null || s.trim().isEmpty() ? dflt : Double.parseDouble(s.trim());
        } catch (RuntimeException e) {
            return dflt;
        }
    }
}
