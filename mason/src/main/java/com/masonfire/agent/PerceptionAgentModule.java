package com.masonfire.agent;

import com.masonfire.spi.AgentModuleConfig;

import com.masonfire.field.FlowFieldSet;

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

    /** 摸黑策略：退回全局最优流场（默认，既有行为）。 */
    public static final String FALLBACK_GLOBAL = "global";
    /** 摸黑策略：走距自己最近的出口（"就近逃生"这一常见本能）。 */
    public static final String FALLBACK_NEAREST = "nearest";

    /** 视觉半径（cell）。0.5 m/cell 下 8 cell = 4 m，约一个人在一个房间里的有效视野。 */
    private int radiusCells = 8;
    /**
     * 视线被烟挡住的浓度阈值，单位与 {@code smoke.field()} 一致（ppm 量级）。
     *
     * <p>默认 500 = 场景里的 {@code behavior.smokeAvoidThreshold}：烟浓到"人开始横移避让"
     * 的程度，也就看不见门了。低于这个浓度的烟**不该挡视线**——它只是慢性吸入，
     * 而这正是"看不见的危险"能造成伤害的前提（第一版把它写成 0.15，等于任何有烟处都挡视线）。
     */
    private double smokeBlock = 500.0;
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

    /**
     * 烟是否也按"局部可观测"处理（默认开）。
     *
     * <p>关掉（{@code -Dmason.perception.smokeAware=false}）就退回"整场烟真值可见"的旧口径，
     * 用于把"烟的可观测性"单独拉出来做消融。
     */
    private boolean smokeAware = true;
    /** 人群共同认知的烟场（全局一张，未探明处为 0）。只由感知写入，决策读它而不是读真值。 */
    private double[] knownSmoke;
    /** 每步对未重新观测到的记忆做指数衰减，避免"烟已散、记忆还在挡路"。 */
    private double smokeMemoryDecay = 0.002;
    /** 已知有烟（> {@link #smokeBlock}）的 cell 数，作观测输出。 */
    private int knownSmokeCells;
    /** 互不相同的个体烟场个数（1 = 全员认知相同）。 */
    private int agentSmokeGroups;

    /**
     * 是否给每个 agent 单独一张烟场 + 一张流场（默认关）。
     *
     * <p>为什么需要它：{@link DefaultAgentModule#flowFor(int)} 默认返回共享那张场，
     * 而 {@code planningSmoke} 只能喂一张烟场 —— 两者叠加，"谁知道什么"永远无法影响
     * 路径，剂量差异必然为 0（实测两个工作点三组逐位相同）。打开本开关后，
     * 每人按自己的认知烟场重建流场，非全知才成为真命题。
     *
     * <p>默认关：既有数值逐位不变；代价是内存与重算时间随人数线性增长。
     */
    private boolean perAgentSmoke = false;
    /**
     * 一个出口都没看见时怎么走（枚举，默认 {@link #FALLBACK_GLOBAL}）。
     *
     * <p>这是"信息不完备时的行为假定"，直接影响结论：摸黑往全局最优走 = 假定人仍按空间记忆行动；
     * 就近走 = 假定人凭本能往最近的门跑；原地等 = 消极对照。默认值保持既有数值逐位不变。
     */
    private String fallbackStrategy = FALLBACK_GLOBAL;
    /** agent → 自己的认知烟场（perAgentSmoke 打开时才有）。 */
    private double[][] agentSmoke;
    /** agent → 自己的流场（perAgentSmoke 打开时才有）。 */
    private FlowFieldSet[] agentField;

    // ------------------------------------------------------------------
    // 信息投放节奏（§39~§41 的实验结论产品化）
    //
    // 实测：同样的感知半径，"早给"与"晚给"能把结局改写成两个极端，而且**信息越全、
    // 决策锁得越早、后续越改不动**（split-exit 8 m 起步 55 步就锁死；16 m 起步要到 107 步）。
    // 所以半径不该是一个常数，而应该是一条"随人还在不在犹豫"曲线。
    // ------------------------------------------------------------------

    /** 投放策略：固定半径（默认，与既有行为逐位相同）。 */
    public static final String REVEAL_FIXED = "fixed";
    /** 投放策略：半径随步数线性放大到上限（曲线式公开）。 */
    public static final String REVEAL_RAMP = "ramp";
    /** 投放策略：线性放大，但"已锁人数"到阈值立即冻结（保住剩余人的可指挥性）。 */
    public static final String REVEAL_ADAPTIVE = "adaptive";

    /** 投放策略（枚举，默认 {@link #REVEAL_FIXED}）。 */
    private String revealPolicy = REVEAL_FIXED;
    /** ramp/adaptive 的半径上限（cell）。 */
    private int revealMaxCells = 64;
    /** ramp/adaptive 每步放大多少 cell。 */
    private double revealStepCells = 0.5;
    /** adaptive 的冻结阈值：已锁人数 / 活动人数。 */
    private double revealLockRatio = 0.5;
    /** 出口选择连续多少步不变才算"已锁"。 */
    private int revealStableSteps = 30;
    /** 当前有效半径（浮点，floor 后使用）。fixed 下恒等于 radiusCells。 */
    private double revealRadius = 8.0;
    /** 放大曲线的计时起点（热改策略或半径时重置）。 */
    private int revealStartStep;
    /** 冻结发生的步号；-1 = 未冻结。 */
    private int revealFrozenStep = -1;
    /** 最近一次 perceive 的步号（热改时用来定位曲线起点）。 */
    private int lastStep;
    /** agent → 上一步的出口选择（判"还在不在犹豫"）。 */
    private short[] lastChosen;
    /** agent → 出口选择连续未变的步数。 */
    private int[] chosenStable;
    /** 已锁人数 / 活动人数（0~1）。 */
    private double lockedRatio;

    // ------------------------------------------------------------------
    // 视野方向性（fovDeg）
    //
    // 半径决定"能看多远"，方向决定"看得见哪一边"。这两件事此前被当成同一件事（全向圆）。
    // 打开方向后会出现回音室：朝哪边走 → 只看得见那个方向的烟和门 → 更坚定朝那边走。
    // 默认 0 = 全向，逐位等于既有行为。
    // ------------------------------------------------------------------

    /** 水平视野角（度）；0 或 360 = 全向（默认）。 */
    private int fovDeg = 0;

    // ------------------------------------------------------------------
    // 排队感知（queueAware）
    //
    // 前三轮（半径、投放节奏、视野）动的都是"危险信息"，而危险信息只能回答"哪个口更安全"，
    // 改动量被场景的路径分歧度死死限住。排队是另一类信息：它不回答"安不安全"，
    // 而回答"值不值得挤"——两个口同时可接受时，它才是唯一能改写路径的东西。
    // ------------------------------------------------------------------

    /** 是否让"门口排队长度"进入出口选择（默认关，关闭时逐位等于既有行为）。 */
    private boolean queueAware = false;
    /** 统计排队时，距出口 cell 多少个 cell 以内的人算在排队。 */
    private int queueRadiusCells = 16;
    /** 为了少排队，愿意多付的归一化综合评分（0 = 只接受同样好的口）。 */
    private double queueMargin = 0.15;
    /** 每个出口此刻的排队人数（queueAware 打开时每步刷新）。 */
    private int[] exitQueue;
    /** 排队偏好被提出的次数（观测：用来区分"没提出"与"提出了但被评分拦下"）。 */
    private int queuePrefHits;
    /** 本步各出口排队人数的最大值（观测）。 */
    private int queueMax;

    /** 方向码 → 单位向量分量：0=北，2=东，4=南，6=西，奇数为对角。 */
    private static final double[] FACE_X = {0, 1, 1, 1, 0, -1, -1, -1};
    private static final double[] FACE_Y = {-1, -1, 0, 1, 1, 1, 0, -1};

    /**
     * 目标向量是否落在以 {@code facing} 为轴、张角 {@code fovDeg} 的锥内。
     *
     * <p>纯几何，抽成静态：为了测这条判据不该拖起整个仿真。{@code fovDeg} 为 0 或 ≥360
     * 一律放行（全向），这是默认零漂移的关键。
     */
    public static boolean inCone(int facing, double dx, double dy, int fovDeg) {
        if (fovDeg <= 0 || fovDeg >= 360) {
            return true;
        }
        double l2 = Math.sqrt(dx * dx + dy * dy);
        if (l2 < 1e-9) {
            return true;   // 目标就在脚下：方向无意义
        }
        int f = facing & 7;
        double hx = FACE_X[f];
        double hy = FACE_Y[f];
        double l1 = Math.sqrt(hx * hx + hy * hy);
        double cos = (hx * dx + hy * dy) / (l1 * l2);
        return cos >= Math.cos(Math.toRadians(fovDeg * 0.5)) - 1e-9;
    }

    /**
     * 排队改选判据（纯函数，便于单测）：当前口排 {@code curQ} 人，
     * 可见口里有比我少至少 2 人的，就返回它；否则 -1。
     *
     * <p>为什么要求"至少少 2 人"而不是"少 1 人"：少 1 人属于统计噪声，
     * 拿它当理由会让人每步来回换口（实测会退化成原地振荡）。
     *
     * @param cur     当前选择的出口（-1 表示还没选，直接不动）
     * @param curQ    当前口的排队人数
     * @param queue   各出口排队人数
     * @param mask    bit i = 1 表示第 i 个出口"我看得见"（看不见就不知道它排多长）
     */
    public static int queuePick(int cur, int curQ, int[] queue, int mask) {
        if (cur < 0 || queue == null || cur >= queue.length || curQ < 2) {
            return -1;
        }
        int best = -1;
        int bestQ = curQ - 1;   // 必须严格少于这个数，即至少少 2 人
        for (int e = 0; e < queue.length; e++) {
            if (e == cur || (mask & (1 << e)) == 0) continue;
            if (queue[e] < bestQ) {
                bestQ = queue[e];
                best = e;
            }
        }
        return best;
    }

    /** 每步刷新各出口的排队人数：出口 cell 周围 {@code queueRadiusCells} 格内的活动人数。 */
    private void computeQueues() {
        if (!queueAware || exitCells == null) {
            return;
        }
        AgentRecords rec = records();
        Grid2D g = gridView();
        if (rec == null || g == null) {
            return;
        }
        if (exitQueue == null || exitQueue.length != exitCells.length) {
            exitQueue = new int[exitCells.length];
        }
        java.util.Arrays.fill(exitQueue, 0);
        int r = clamp(queueRadiusCells, 1, 64);
        for (int i = 0; i < rec.count; i++) {
            if (!rec.state(i).isActive()) continue;
            int cell = rec.cellIndex[i];
            if (cell < 0) continue;
            int cx = g.ix(cell);
            int cy = g.iy(cell);
            for (int e = 0; e < exitCells.length; e++) {
                int[] cells = exitCells[e];
                if (cells == null) continue;
                for (int k = 0; k < cells.length; k++) {
                    int d = Math.abs(g.ix(cells[k]) - cx) + Math.abs(g.iy(cells[k]) - cy);
                    if (d <= r) {
                        exitQueue[e]++;
                        break;
                    }
                }
            }
        }
        int mx = 0;
        for (int e = 0; e < exitQueue.length; e++) {
            if (exitQueue[e] > mx) mx = exitQueue[e];
        }
        queueMax = mx;
    }

    /** 本步真正生效的视觉半径（cell）：fixed 等于 {@link #radiusCells}。 */
    public int effectiveRadius() {
        return clamp((int) Math.floor(revealRadius), 1, 256);
    }

    /** 已锁人数占比（0~1），观测用。 */
    public double lockedRatio() {
        return lockedRatio;
    }

    /**
     * 放大曲线的纯函数形式（便于单测）：{@code base + perStep × elapsed}，夹在 [1, max]。
     *
     * <p>抽成静态是为了让"曲线本身"可被单测覆盖，而不必拖起整个仿真。
     */
    public static int rampRadius(int base, int max, double perStep, int elapsedSteps) {
        int b = clamp(base, 1, 256);
        if (perStep <= 0.0 || elapsedSteps <= 0) {
            return b;
        }
        int r = (int) Math.floor(b + perStep * elapsedSteps);
        return clamp(r, 1, Math.max(1, max));
    }

    /** 某 agent 是不是走"独立认知"这条路（观测 / 测试用）。 */
    public boolean perAgentSmoke() {
        return perAgentSmoke && agentField != null;
    }

    /** 独立认知流场的张数（去重前的原始张数）。 */
    public int perAgentFieldCount() {
        return agentField == null ? 0 : agentField.length;
    }

    @Override
    public String id() {
        return ID;
    }

    @Override
    public String version() {
        return VERSION;
    }

    /**
     * 运行中热改（不重建、不清零）：只处理本模块声明为 {@code hot} 的参数。
     *
     * <p>这些都是"改了立刻影响下一步决策"的标量，不需要重建数组；调用方已按 spec 校验过范围，
     * 这里再夹一次边界，防止绕过面板的调用把值打穿。
     *
     * @return true = 已生效；false = 本模块不支持该键
     */
    @Override
    public boolean applyOption(String key, String value) {
        if (key == null || value == null) {
            return false;
        }
        String v = value.trim();
        try {
            if (KEY_LAYERS.equals(key) || KEY_HERDING_MARGIN.equals(key) || KEY_COMMIT_STEPS.equals(key)
                    || KEY_COMMIT_RELEASE.equals(key) || KEY_AUTHORITY.equals(key)
                    || KEY_HOLD_STEPS.equals(key) || KEY_CROWD_SLOWDOWN.equals(key)
                    || KEY_STOP_DUTY.equals(key)) {
                // 策略零件与其容忍度是父类的，转发；热改后立即对下一步生效
                return super.applyOption(key, v);
            }
            if ("mason.perception.radiusCells".equals(key)) {
                radiusCells = clamp(Integer.parseInt(v), 1, 256);
                // 基数变了，曲线要跟着重算，否则 fixed 档热改半径会不生效
                revealRadius = radiusCells;
                revealStartStep = lastStep;
                revealFrozenStep = -1;
            } else if ("mason.perception.smokeBlock".equals(key)) {
                smokeBlock = clamp(Double.parseDouble(v), 0.0, 1.0e6);
            } else if ("mason.perception.occlusion".equals(key)) {
                occlusion = "true".equalsIgnoreCase(v) || "1".equals(v);
            } else if ("mason.perception.smokeMemoryDecay".equals(key)) {
                smokeMemoryDecay = clamp(Double.parseDouble(v), 0.0, 0.5);
            } else if ("mason.perception.fallback".equals(key)) {
                String s = v.toLowerCase(java.util.Locale.ROOT);
                if (!FALLBACK_GLOBAL.equals(s) && !FALLBACK_NEAREST.equals(s)) {
                    return false;
                }
                fallbackStrategy = s;
            } else if ("mason.perception.revealPolicy".equals(key)) {
                String s = v.toLowerCase(java.util.Locale.ROOT);
                if (!REVEAL_FIXED.equals(s) && !REVEAL_RAMP.equals(s)
                        && !REVEAL_ADAPTIVE.equals(s)) {
                    return false;
                }
                revealPolicy = s;
                // 换策略等于换一条曲线：从当前步重新起算，并把冻结状态清掉
                revealStartStep = lastStep;
                revealFrozenStep = -1;
                revealRadius = radiusCells;
            } else if ("mason.perception.revealMaxCells".equals(key)) {
                revealMaxCells = clamp(Integer.parseInt(v), 1, 256);
            } else if ("mason.perception.revealStepCells".equals(key)) {
                revealStepCells = clamp(Double.parseDouble(v), 0.0, 8.0);
            } else if ("mason.perception.revealLockRatio".equals(key)) {
                revealLockRatio = clamp(Double.parseDouble(v), 0.0, 1.0);
            } else if ("mason.perception.revealStableSteps".equals(key)) {
                revealStableSteps = clamp(Integer.parseInt(v), 1, 500);
            } else if ("mason.perception.fovDeg".equals(key)) {
                fovDeg = clamp(Integer.parseInt(v), 0, 360);
            } else if ("mason.perception.queueAware".equals(key)) {
                queueAware = "true".equalsIgnoreCase(v) || "1".equals(v);
            } else if ("mason.perception.queueRadiusCells".equals(key)) {
                queueRadiusCells = clamp(Integer.parseInt(v), 1, 64);
            } else if ("mason.perception.queueMargin".equals(key)) {
                queueMargin = clamp(Double.parseDouble(v), 0.0, 2.0);
            } else {
                return false;
            }
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * 回报某个参数当前的真实生效值，供热改时在响应里给出准确的 {@code previous}。
     *
     * @return 当前值字符串；未声明的键返回 null
     */
    @Override
    public String optionValue(String key) {
        if (key == null) {
            return null;
        }
        if ("mason.perception.radiusCells".equals(key)) {
            return String.valueOf(radiusCells);
        } else if (KEY_LAYERS.equals(key) || KEY_HERDING_MARGIN.equals(key) || KEY_COMMIT_STEPS.equals(key)
                || KEY_COMMIT_RELEASE.equals(key) || KEY_AUTHORITY.equals(key)
                    || KEY_HOLD_STEPS.equals(key) || KEY_CROWD_SLOWDOWN.equals(key)
                    || KEY_STOP_DUTY.equals(key)) {
            return super.optionValue(key);
        } else if ("mason.perception.smokeBlock".equals(key)) {
            return trimNum(smokeBlock);
        } else if ("mason.perception.occlusion".equals(key)) {
            return String.valueOf(occlusion);
        } else if ("mason.perception.smokeMemoryDecay".equals(key)) {
            return trimNum(smokeMemoryDecay);
        } else if ("mason.perception.fallback".equals(key)) {
            return fallbackStrategy;
        } else if ("mason.perception.revealPolicy".equals(key)) {
            return revealPolicy;
        } else if ("mason.perception.revealMaxCells".equals(key)) {
            return String.valueOf(revealMaxCells);
        } else if ("mason.perception.revealStepCells".equals(key)) {
            return trimNum(revealStepCells);
        } else if ("mason.perception.revealLockRatio".equals(key)) {
            return trimNum(revealLockRatio);
        } else if ("mason.perception.revealStableSteps".equals(key)) {
            return String.valueOf(revealStableSteps);
        } else if ("mason.perception.fovDeg".equals(key)) {
            return String.valueOf(fovDeg);
        } else if ("mason.perception.queueAware".equals(key)) {
            return String.valueOf(queueAware);
        } else if ("mason.perception.queueRadiusCells".equals(key)) {
            return String.valueOf(queueRadiusCells);
        } else if ("mason.perception.queueMargin".equals(key)) {
            return trimNum(queueMargin);
        } else if ("mason.perception.smokeAware".equals(key)) {
            return String.valueOf(smokeAware);
        } else if ("mason.perception.perAgentSmoke".equals(key)) {
            return String.valueOf(perAgentSmoke);
        }
        return null;
    }

    private static String trimNum(double d) {
        if (d == Math.rint(d) && Math.abs(d) < 1.0e7) {
            return String.valueOf((long) d);
        }
        return java.math.BigDecimal.valueOf(d).stripTrailingZeros().toPlainString();
    }

    /**
     * 面板可调参数清单（单源真源）：{@code /components} 直接序列化本表，前端据此渲染控件。
     *
     * <p>范围与 {@code init} 里的 {@code clamp()} 保持一致，但校验更严格——越界直接拒绝
     * （CFG-009），不静默截断，避免"看着改了其实是另一个值"。
     */
    @Override
    public java.util.List<AgentOptionSpec> optionSpecs() {
        // 先带出父类的策略零件多选（herding/lateral/rescue），再追加感知自己的项：
        // 面板上一屏能同时选「行为零件组合」和「感知能力」，不用换模块
        java.util.List<AgentOptionSpec> out =
                new java.util.ArrayList<AgentOptionSpec>(super.optionSpecs());
        out.addAll(java.util.Arrays.asList(
                AgentOptionSpec.ofBool("mason.perception.smokeAware", "true",
                        "烟按局部感知",
                        "关掉=整场烟真值可见，作全知对照（消融实验用）"),
                AgentOptionSpec.ofIntHot("mason.perception.radiusCells", "8", "1", "256", "cell",
                        "视觉半径",
                        "0.5 m/cell；8 cell = 4 m。同时门控「看得见哪个出口」与「看得见多远的烟」"),
                AgentOptionSpec.ofDoubleHot("mason.perception.smokeBlock", "500", "0", "1000000", "ppm",
                        "浓烟遮挡阈值",
                        "高于此浓度的烟挡住视线；0 = 烟不挡视线。应与 behavior.smokeAvoidThreshold 同量级"),
                AgentOptionSpec.ofBoolHot("mason.perception.occlusion", "true",
                        "墙体/烟遮挡",
                        "关掉只留半径门控，作消融对照"),
                AgentOptionSpec.ofBool("mason.perception.perAgentSmoke", "false",
                        "个体认知烟场",
                        "每人一张认知烟场 + 一张流场（需烟按局部感知）。开启后「非全知」才真正影响路径；代价是内存与重算时间随人数线性增长"),
                AgentOptionSpec.ofDoubleHot("mason.perception.smokeMemoryDecay", "0.002", "0", "0.5", "/step",
                        "烟记忆衰减",
                        "每步对未重新观测到的记忆做指数衰减，避免「烟已散、记忆还在挡路」"),
                AgentOptionSpec.ofEnumHot("mason.perception.fallback", FALLBACK_GLOBAL,
                        FALLBACK_GLOBAL + "," + FALLBACK_NEAREST,
                        "看不见门时怎么走",
                        "global=退回全局最优流场（默认）；nearest=凭本能朝最近的出口走。这是「信息不完备时的行为假定」，会直接改变结论"),
                AgentOptionSpec.ofEnumHot("mason.perception.revealPolicy", REVEAL_FIXED,
                        REVEAL_FIXED + "," + REVEAL_RAMP + "," + REVEAL_ADAPTIVE,
                        "信息投放节奏",
                        "fixed=半径恒定（默认，与原行为逐位相同）；ramp=半径随步数放大到上限；adaptive=放大到「已锁人数」达阈值即冻结，把可指挥性留给剩下的人"),
                AgentOptionSpec.ofIntHot("mason.perception.revealMaxCells", "64", "1", "256", "cell",
                        "投放大到多大",
                        "ramp/adaptive 的半径上限。32 m = 覆盖整层，等于全知"),
                AgentOptionSpec.ofDoubleHot("mason.perception.revealStepCells", "0.5", "0", "8", "cell/step",
                        "每步放大多少",
                        "0 = 只按上限一次性放开；0.5 ≈ 每 2 步多 1 格（0.5 m）"),
                AgentOptionSpec.ofDoubleHot("mason.perception.revealLockRatio", "0.5", "0", "1", "",
                        "冻结阈值（已锁比例）",
                        "adaptive 专用：出口选择连续稳定的人占比达到此值即停止放大。0 = 立刻冻，1 = 永不冻"),
                AgentOptionSpec.ofIntHot("mason.perception.revealStableSteps", "30", "1", "500", "step",
                        "锁定判据：连续稳定步数",
                        "出口选择连续这么多步不变才算「已锁」。实测 split-exit 的锁定发生在 70~140 步，30 步判据能分开「犹豫」与「已定」"),
                AgentOptionSpec.ofIntHot("mason.perception.fovDeg", "0", "0", "360", "°",
                        "水平视野角",
                        "0 = 全向（默认，只看半径）。设为 90~180 后，人只看得见朝向前方锥内的烟与出口——半径管「看多远」，它管「看哪一边」"),
                AgentOptionSpec.ofBoolHot("mason.perception.queueAware", "false",
                        "看得见排队",
                        "打开后，出口附近（queueRadiusCells 内）的人数进入出口选择：当前口明显更挤、另一个看得见的口更空时倾向换过去。默认关，关掉时逐位等于既有行为"),
                AgentOptionSpec.ofIntHot("mason.perception.queueRadiusCells", "16", "1", "64", "cell",
                        "排队统计半径",
                        "距出口 cell 多少格以内的人算在排队。实测应不小于视觉半径：6 m 一个人都数不到，8 m 才开始生效——「看得见队伍」才谈得上躲队伍"),
                AgentOptionSpec.ofDoubleHot("mason.perception.queueMargin", "0.15", "0", "2", "",
                        "为不排队愿多走多少",
                        "换口的评分容忍：空口的路程评分比最优点高出这个值以内才换。0 = 只接受评分一样好的口，值越大越愿意绕远")));
        return out;
    }

    @Override
    public void init(AgentModuleConfig cfg, SimContext ctx) throws ConfigException, SimException {
        super.init(cfg, ctx);
        this.radiusCells = clamp(intProp(ctx, "mason.perception.radiusCells", 8), 1, 256);
        this.smokeBlock = clamp(doubleProp(ctx, "mason.perception.smokeBlock", 500.0), 0.0, 1.0e6);
        this.occlusion = boolProp(ctx, "mason.perception.occlusion", true);
        this.smokeAware = boolProp(ctx, "mason.perception.smokeAware", true);
        this.smokeMemoryDecay = clamp(
                doubleProp(ctx, "mason.perception.smokeMemoryDecay", 0.002), 0.0, 0.5);
        this.perAgentSmoke = boolProp(ctx, "mason.perception.perAgentSmoke", false);
        this.fallbackStrategy = strProp(ctx, "mason.perception.fallback", FALLBACK_GLOBAL);
        this.revealPolicy = revealProp(ctx, "mason.perception.revealPolicy", REVEAL_FIXED);
        this.revealMaxCells = clamp(intProp(ctx, "mason.perception.revealMaxCells", 64), 1, 256);
        this.revealStepCells = clamp(
                doubleProp(ctx, "mason.perception.revealStepCells", 0.5), 0.0, 8.0);
        this.revealLockRatio = clamp(
                doubleProp(ctx, "mason.perception.revealLockRatio", 0.5), 0.0, 1.0);
        this.revealStableSteps = clamp(
                intProp(ctx, "mason.perception.revealStableSteps", 30), 1, 500);
        this.revealRadius = radiusCells;
        this.revealStartStep = 0;
        this.revealFrozenStep = -1;
        this.lastStep = 0;
        this.lockedRatio = 0.0;
        this.fovDeg = clamp(intProp(ctx, "mason.perception.fovDeg", 0), 0, 360);
        this.queueAware = boolProp(ctx, "mason.perception.queueAware", false);
        this.queueRadiusCells = clamp(intProp(ctx, "mason.perception.queueRadiusCells", 16), 1, 64);
        this.queueMargin = clamp(doubleProp(ctx, "mason.perception.queueMargin", 0.15), 0.0, 2.0);
        this.exitQueue = queueAware ? new int[0] : null;
        if (smokeAware) {
            this.knownSmoke = new double[gridView().size()];
        }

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
        this.lastChosen = new short[n];
        this.chosenStable = new int[n];
        for (int i = 0; i < n; i++) {
            this.lastChosen[i] = -1;
        }
        if (perAgentSmoke && smokeAware) {
            int cells = g.size();
            this.agentSmoke = new double[n][];
            for (int i = 0; i < n; i++) {
                agentSmoke[i] = new double[cells];
            }
            this.agentField = new FlowFieldSet[n];
        }
    }

    /**
     * 共享流场重算完成后，为每个 agent 按自己的认知烟场重建一份（perAgentSmoke 打开时）。
     *
     * <p>拥堵代价必须挂同一份 {@code crowdView()}，否则"认知差异"和"拥堵口径差异"会混在一起，
     * 结果无法归因。
     */
    @Override
    protected void onFieldSetRecomputed(double[] smoke, int step) {
        if (!perAgentSmoke || agentField == null || agentSmoke == null) {
            return;
        }
        for (int i = 0; i < agentField.length; i++) {
            agentField[i] = new FlowFieldSet(gridView(), configView(), agentSmoke[i], step);
            crowdView().rebuildPaths(agentField[i]);
        }
    }

    /**
     * 某 agent 决策用哪张流场：独立认知时给自己的那一张，否则退回共享（默认路径）。
     */
    @Override
    protected FlowFieldSet flowFor(int agent) {
        if (!perAgentSmoke || agentField == null || agent < 0 || agent >= agentField.length) {
            return flowFields();
        }
        FlowFieldSet f = agentField[agent];
        return f == null ? flowFields() : f;
    }

    @Override
    public void step(SimContext ctx, double dt) throws SimException {
        perceive(ctx);
        // 队列用"上一步末"的人数：决策发生在本步内部，不能自己看自己
        computeQueues();
        super.step(ctx, dt);
    }

    /**
     * 排队偏好：当前口挤得厉害、且另一个"看得见"的口明显空，就倾向换过去。
     *
     * <p>真正的采纳还要过出口评分的容忍度（{@link #preferenceMargin()}）——排队少但绕远太多，
     * 评分会把它拦下来，人不会为了不排队去钻烟。
     */
    @Override
    protected int preferredExitFor(int agent, int cell) {
        // 权威广播：信任度 > 0 时把广播口当「偏好」注入。广播原本只进候选集合，
        // 一旦评分发现它更差就被推翻（guidanceRejected）——这正是「消息只改目标、
        // 没改信念」的表现。信任度给的就是那点「明知它更远也认」的容忍度。
        if (authorityStrength() > 0.0) {
            int g = guidanceTargetFor(agent);
            if (g >= 0 && g < flowFor(agent).exitCount()) {
                return g;
            }
        }
        if (!queueAware || exitQueue == null || sighted == null
                || agent < 0 || agent >= sighted.length) {
            return -1;
        }
        int cur = records().chosenExit[agent];
        if (cur < 0 || cur >= exitQueue.length) {
            return -1;
        }
        int pick = queuePick(cur, exitQueue[cur], exitQueue, sighted[agent]);
        if (pick >= 0) {
            queuePrefHits++;
        }
        return pick;
    }

    /** 排队偏好的评分容忍：只有打开 queueAware 才非 0，不影响从众那条路径（它用自己的 herdingMargin）。 */
    @Override
    protected double preferenceMargin() {
        return queueAware ? queueMargin : 0.0;
    }

    /**
     * 决策用的烟场：默认给"人群共同认知"的那一张，而不是内核真值。
     *
     * <p>语义：一个 agent 站在 4 m 外看不见的浓烟，不该影响它是往左还是往右；
     * 只有被人（自己或同伴）真正看过、记住的烟，才进入路径代价与避烟判断。
     * 剂量累积仍走真值（你站在烟里当然会吸），与"感知"是两件事。
     */
    @Override
    protected double[] planningSmoke(SimContext ctx, double[] truth) {
        if (!smokeAware || knownSmoke == null) {
            return truth;
        }
        return knownSmoke;
    }

    /** 本步有没有用过"局部烟场"（可用于断言 / 观测）。 */
    public boolean smokeAware() {
        return smokeAware && knownSmoke != null;
    }

    /** 当前已知有烟（> smokeBlock）的 cell 数。 */
    public int knownSmokeCells() {
        return knownSmokeCells;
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
        int g2 = guidanceExit2Index();
        if (g2 >= 0 && g2 != g) {
            mask |= (1 << g2);
        }
        if (mask == 0) {
            fallbackAgentSteps++;
            if (FALLBACK_NEAREST.equals(fallbackStrategy)) {
                int near = nearestExitIndex(cell);
                // 仍算"摸黑"（fallbackAgentSteps 已计），只是策略性地朝最近的门走
                return near < 0 ? -1 : (1 << near);
            }
            return -1;
        }
        return mask;
    }

    /** 距 cell 最近的出口下标（曼哈顿距离，出口取离自己最近的那个 cell）。 */
    protected int nearestExitIndex(int cell) {
        Grid2D g = gridView();
        if (g == null || exitCells == null || exitCells.length == 0 || cell < 0) {
            return -1;
        }
        int cx = g.ix(cell);
        int cy = g.iy(cell);
        int best = -1;
        int bestD = Integer.MAX_VALUE;
        for (int x = 0; x < exitCells.length; x++) {
            int d = Integer.MAX_VALUE;
            for (int c : exitCells[x]) {
                int dd = Math.abs(g.ix(c) - cx) + Math.abs(g.iy(c) - cy);
                if (dd < d) {
                    d = dd;
                }
            }
            if (d < bestD) {
                bestD = d;
                best = x;
            }
        }
        return best;
    }

    // ------------------------------------------------------------------
    // 感知
    // ------------------------------------------------------------------

    private void perceive(SimContext ctx) {
        AgentRecords rec = records();
        Grid2D g = gridView();
        if (rec == null || exitCells == null) {
            return;
        }
        // 必须取内核真值：set.smokeSnapshot() 在开启烟感知后指向"认知烟场"，用它判断
        // "看不看得见门"会形成自我循环
        double[] smoke = ctx.smoke == null ? null : ctx.smoke.field();
        int e = exitCells.length;
        int fullMask = (e >= 31) ? -1 : ((1 << e) - 1);
        // 信息投放节奏：先判"还有几个人在犹豫"，再决定这一步该放开多大半径
        this.lastStep = ctx.step;
        updateChoiceStability(rec);
        advanceReveal();
        if (smokeAware) {
            decayKnownSmoke();
        }
        for (int i = 0; i < rec.count; i++) {
            if (!rec.state(i).isActive()) continue;
            int cell = rec.cellIndex[i];
            if (cell < 0) continue;
            int cx = g.ix(cell);
            int cy = g.iy(cell);
            int facing = rec.facing[i] & 7;
            // 烟感知与"出口是否看全"无关：出口都看全了也照样只看得见身边的烟
            if (smokeAware) {
                observeSmoke(g, smoke, cx, cy, i, facing);
            }
            if (fullMask >= 0 && sighted[i] == fullMask) continue;   // 全都看见过，跳过
            for (int x = 0; x < e; x++) {
                if ((sighted[i] & (1 << x)) != 0) continue;
                if (visible(g, smoke, cx, cy, exitCells[x], facing)) {
                    sighted[i] |= (1 << x);
                    if (firstSightStep[i] < 0) firstSightStep[i] = ctx.step;
                }
            }
        }
        if (smokeAware) {
            countKnownSmoke();
        }
    }

    /**
     * 统计"还有几个人在犹豫"：出口选择连续 {@code revealStableSteps} 步不变的人算已锁。
     *
     * <p>为什么用"选择是否在变"而不是"是否看见门"：实测看见门发生得很晚（split-exit 要到
     * 400 步），而决策锁定发生在 70~140 步——两者差一个数量级，拿看见门当判据会把窗口判没。
     */
    private void updateChoiceStability(AgentRecords rec) {
        if (chosenStable == null || lastChosen == null || chosenStable.length < rec.count) {
            return;
        }
        int active = 0;
        int locked = 0;
        for (int i = 0; i < rec.count; i++) {
            if (!rec.state(i).isActive()) {
                lastChosen[i] = -1;
                chosenStable[i] = 0;
                continue;
            }
            short c = rec.chosenExit[i];
            if (c >= 0 && c == lastChosen[i]) {
                chosenStable[i]++;
            } else {
                chosenStable[i] = 0;
            }
            lastChosen[i] = c;
            active++;
            if (chosenStable[i] >= revealStableSteps) {
                locked++;
            }
        }
        lockedRatio = active == 0 ? 0.0 : (double) locked / active;
    }

    /** 按策略推进"有效半径"：fixed 恒等于基数，ramp 线性放大，adaptive 到阈值即冻结。 */
    private void advanceReveal() {
        if (!REVEAL_RAMP.equals(revealPolicy) && !REVEAL_ADAPTIVE.equals(revealPolicy)) {
            revealRadius = radiusCells;
            return;
        }
        if (revealFrozenStep >= 0) {
            return;   // 已冻结：半径停在冻结那一刻，后来的信息只给没锁的人
        }
        revealRadius = rampRadius(radiusCells, revealMaxCells, revealStepCells,
                lastStep - revealStartStep);
        if (REVEAL_ADAPTIVE.equals(revealPolicy) && lockedRatio >= revealLockRatio) {
            revealFrozenStep = lastStep;
        }
    }

    /** 记忆衰减：没人再看见的烟慢慢淡出认知（避免"烟散了、记忆还挡路"）。 */
    private void decayKnownSmoke() {        if (smokeMemoryDecay <= 0 || knownSmoke == null) {
            return;
        }
        double keep = 1.0 - smokeMemoryDecay;
        for (int i = 0; i < knownSmoke.length; i++) {
            if (knownSmoke[i] > 1e-6) {
                knownSmoke[i] *= keep;
                if (knownSmoke[i] < 1e-6) knownSmoke[i] = 0.0;
            }
        }
        if (agentSmoke != null) {
            for (int a = 0; a < agentSmoke.length; a++) {
                double[] m = agentSmoke[a];
                for (int i = 0; i < m.length; i++) {
                    if (m[i] > 1e-6) {
                        m[i] *= keep;
                        if (m[i] < 1e-6) m[i] = 0.0;
                    }
                }
            }
        }
    }

    /**
     * 把半径内、视线可达的烟写进人群认知。
     *
     * <p>只处理"真的有烟"的 cell（其余按 0 = 未见即无烟），因此代价与烟区面积成正比，
     * 不随网格面积涨。
     */
    private void observeSmoke(Grid2D g, double[] truth, int cx, int cy, int agent, int facing) {
        if (truth == null || knownSmoke == null) {
            return;
        }
        double[] mine = (agentSmoke != null && agent >= 0 && agent < agentSmoke.length)
                ? agentSmoke[agent] : null;
        int r = effectiveRadius();
        int x0 = Math.max(0, cx - r);
        int x1 = Math.min(g.nx() - 1, cx + r);
        int y0 = Math.max(0, cy - r);
        int y1 = Math.min(g.ny() - 1, cy + r);
        for (int y = y0; y <= y1; y++) {
            for (int x = x0; x <= x1; x++) {
                int idx = g.index(x, y);
                double v = idx < truth.length ? truth[idx] : 0.0;
                // 共享图与个体图各自判"是否有新信息"：共享图可能已知，个体仍不知道
                boolean newForShared = v > 1e-6 && v > knownSmoke[idx];
                boolean newForMine = mine != null && v > 1e-6 && v > mine[idx];
                if (!newForShared && !newForMine) {
                    continue;
                }
                // 视野角：先判方向再判遮挡，Bresenham 最贵所以放最后
                if (!inCone(facing, x - cx, y - cy, fovDeg)) {
                    continue;
                }
                if (occlusion && !lineOfSight(g, cx, cy, x, y)) {
                    continue;
                }
                knownSmoke[idx] = Math.max(knownSmoke[idx], v);
                if (mine != null) {
                    mine[idx] = Math.max(mine[idx], v);
                }
            }
        }
    }

    private void countKnownSmoke() {
        int c = 0;
        for (int i = 0; i < knownSmoke.length; i++) {
            if (knownSmoke[i] > smokeBlock) c++;
        }
        knownSmokeCells = c;
        // 个体认知的"分岔度"：有多少个互不相同的个体烟场。恒为 1 说明大家看到的一样，
        // 那么"每人一张场"等价于共享场，数值必然相同——这是判断改造有没有起作用的硬指标。
        if (agentSmoke != null) {
            java.util.HashSet<Long> sigs = new java.util.HashSet<Long>();
            for (int a = 0; a < agentSmoke.length; a++) {
                double[] m = agentSmoke[a];
                long h = 1125899906842597L;
                for (int i = 0; i < m.length; i++) {
                    // 用 1e-6 而不是 smokeBlock：签名要反映"看到过哪些 cell"，
                    // 阈值会随参数变，拿它判重会把"都看见了但都不到阈值"误判成"都没看见"
                    if (m[i] > 1e-6) {
                        h = 31L * h + i;
                    }
                }
                sigs.add(h);
            }
            agentSmokeGroups = sigs.size();
        }
    }

    /** 互不相同的个体烟场个数（1 = 全员认知相同）。 */
    public int agentSmokeGroups() {
        return agentSmokeGroups;
    }

    /** 纯几何视线（只查墙）。 */
    private boolean lineOfSight(Grid2D g, int x0, int y0, int x1, int y1) {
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
            if (x == x1 && y == y1) return true;
            if (g.cellTypeAt(idx) == Grid2D.IMPASSABLE) return false;
        }
        return false;
    }

    /** 出口是否可见：距离 + 视野锥 + Bresenham 视线（墙 / 浓烟都算遮挡）。 */
    private boolean visible(Grid2D g, double[] smoke, int cx, int cy, int[] cells, int facing) {
        if (cells == null) return false;
        int r = effectiveRadius();
        for (int k = 0; k < cells.length; k++) {
            int ec = cells[k];
            int ex = g.ix(ec);
            int ey = g.iy(ec);
            if (Math.abs(ex - cx) > r || Math.abs(ey - cy) > r) continue;
            if (!inCone(facing, ex - cx, ey - cy, fovDeg)) continue;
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
        m.put("perceptionSmokeAware", smokeAware);
        m.put("perceptionPerAgentSmoke", perAgentSmoke());
        m.put("perceptionFallback", fallbackStrategy);
        m.put("knownSmokeCells", knownSmokeCells);
        m.put("agentSmokeGroups", agentSmokeGroups);
        m.put("sighted", sightedCount());
        m.put("avgFirstSightStep", Math.round(averageFirstSightStep() * 10.0) / 10.0);
        m.put("fallbackAgentSteps", fallbackAgentSteps);
        m.put("perceptionRevealPolicy", revealPolicy);
        m.put("perceptionEffectiveRadius", effectiveRadius());
        m.put("perceptionLockedRatio", Math.round(lockedRatio * 1000.0) / 1000.0);
        m.put("perceptionRevealFrozenStep", revealFrozenStep);
        m.put("perceptionFovDeg", fovDeg);
        m.put("perceptionQueueAware", queueAware);
        m.put("perceptionQueueMargin", queueMargin);
        if (exitQueue != null && exitQueue.length > 0) {
            int total = 0;
            for (int q : exitQueue) total += q;
            m.put("perceptionQueueTotal", total);
            m.put("perceptionQueueMax", queueMax);
            m.put("perceptionQueuePrefHits", queuePrefHits);
        }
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

    private static int intProp(SimContext ctx, String key, int dflt) {
        try {
            String s = raw(ctx, key);
            return s == null || s.trim().isEmpty() ? dflt : Integer.parseInt(s.trim());
        } catch (RuntimeException e) {
            return dflt;
        }
    }

    private static double doubleProp(SimContext ctx, String key, double dflt) {
        try {
            String s = raw(ctx, key);
            return s == null || s.trim().isEmpty() ? dflt : Double.parseDouble(s.trim());
        } catch (RuntimeException e) {
            return dflt;
        }
    }

    private static boolean boolProp(SimContext ctx, String key, boolean dflt) {
        String s = raw(ctx, key);
        return s == null ? dflt : !"false".equalsIgnoreCase(s.trim());
    }

    /**
     * 摸黑策略专用：只认 global / nearest，其余一律退回 global。
     *
     * <p>注意它**不能**拿来读别的枚举——它会把任何非 nearest 的值都映射成 global
     * （第一版拿它读 revealPolicy，ramp/adaptive 全被吞成 global，参数"生效"但结果逐位不变）。
     */
    private static String strProp(SimContext ctx, String key, String dflt) {
        String s = raw(ctx, key);
        if (s == null || s.trim().isEmpty()) {
            return dflt;
        }
        String v = s.trim().toLowerCase(java.util.Locale.ROOT);
        return FALLBACK_NEAREST.equals(v) ? FALLBACK_NEAREST : FALLBACK_GLOBAL;
    }

    /** 投放策略专用：三个候选之一才认，拼错退回默认值（而不是静默变成 fixed）。 */
    private static String revealProp(SimContext ctx, String key, String dflt) {
        String s = raw(ctx, key);
        if (s == null || s.trim().isEmpty()) {
            return dflt;
        }
        String v = s.trim().toLowerCase(java.util.Locale.ROOT);
        if (REVEAL_FIXED.equals(v) || REVEAL_RAMP.equals(v) || REVEAL_ADAPTIVE.equals(v)) {
            return v;
        }
        return dflt;
    }

    /** 运行期选项优先，其次 {@code -D}，都没有才用默认。 */
    private static String raw(SimContext ctx, String key) {
        if (ctx != null && ctx.agentOptions != null) {
            String v = ctx.agentOptions.get(key);
            if (v != null) {
                return v;
            }
        }
        return System.getProperty(key);
    }
}







