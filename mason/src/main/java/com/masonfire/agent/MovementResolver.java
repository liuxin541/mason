package com.masonfire.agent;

import com.masonfire.field.ExitFlowModel;

import com.masonfire.grid.Grid2D;

/**
 * PRD-PROD v2.6 §6.2.1（整数毫 cell 累加器）+ §6.2.4（ID 字典序串行）+
 * §6.2.2 L2（每步避烟）+ §6.2.6（七方向侧向绕行）+ §6.2.3（stuck 判定）。
 *
 * <p>Phase 3b 范围：
 * <ul>
 *   <li>累加器用 int 毫 cell，half-even 舍入；</li>
 *   <li>单步最多移动 maxCellsPerStep；</li>
 *   <li>主方向 next cell 不可通行/容量满/烟气超阈值 → 尝试七方向侧向绕行；</li>
 *   <li>绕行成功则消耗一次移动机会、累加器照扣、facing 更新为新方向；</li>
 *   <li>全不可用 → waiting，累加器保留；</li>
 *   <li>stuckCounter ≥ stuckTimeout → state=STUCK（可恢复）。</li>
 * </ul>
 */
public final class MovementResolver {

    private final Grid2D grid;
    private final AgentRecords records;
    private final int cellCapacity;
    private int[] perCellCap; // V0.3b: 出口宽度覆盖，null=全局；FR-14 动态出口后可变
    private final int maxCellsPerStep;
    private final int baseSpeedMilli;
    private final double smokeSpeedPenalty;
    private final double smokeAvoidThreshold;
    private final int stuckTimeout;
    /** 侧向避让开关：可在运行中热改（策略零件多选），因此不是 final。 */
    private boolean lateralAvoidEnabled;
    private final LateralAvoider lateral;
    /** 出口通行模型；null = V1.0 行为（出口 cell 按容量占用，终态后永久占用）。 */
    private ExitFlowModel exitFlow;

    /**
     * 就地避险的最长等待步数（0 = 关闭，逐位等于既有行为）。
     *
     * <p>语义：当前进方向被烟挡住时，不是硬闯也不是绕行，而是「就地等一下」。
     * 这是疏散里唯一一个「不动」的动作——前 47 节全部在决定「往哪走」，这一节决定「走不走」。
     */
    private int holdSteps;
    /** 每个 agent 已经就地等了多少步（不借用 {@code waitingStreak}，否则会污染 stuck 统计与重算触发）。 */
    private int[] holdStreak;
    /** 本步有多少人选择就地等待（观测）。 */
    private int holdWaits;
    /** 累计等待的「人·步」（观测，比人数更能说明代价）。 */
    private long holdAgentSteps;
    /** 本步有多少人被拥挤减速过（观测，用来确认参数真的触发了）。 */
    private int crowdSteps;

    /** 每人还剩多少步停令（0 = 无停令或已用完）。外部下发，一次用完自动解除。 */
    private int[] orderHoldLeft;
    /** 占空比停令：每人每个周期里停几步（0 = 不参与）。 */
    private int[] orderHoldStop;
    /** 占空比停令：每人自下发以来走了多少步（取模得到相位）。 */
    private int[] orderHoldPhase;
    /** 停令周期长度（0 = 一次性停令）。 */
    private int orderHoldPeriod;
    /** 占空比相位：0 = 全员同相，1 = 按序号错开。 */
    private int orderHoldStagger;

    /** 参数化停的占空比（0 = 关闭）与其换算出的周期内停步数。 */
    private double stopDuty;
    private int stopDutySteps;
    /** 参数化停的每人相位（每步自增，取模得到相位）。 */
    private int[] stopDutyPhase;
    /** 本步因参数化停原地不动的人数 / 累计人·步（观测）。 */
    private int stopDutyWaits;
    private long stopDutyAgentSteps;

    /** 参数化停的固定周期（步）。固定值而不是参数，是为了让它只剩一个可扫的维度。 */
    public static final int STOP_DUTY_PERIOD = 20;
    /** 本步有多少人因停令原地不动（观测）。 */
    private int orderHoldWaits;
    /** 累计因停令停下的人·步（观测）。 */
    private long orderHoldAgentSteps;
    /** 本轮停令覆盖到的人数（观测，用来区分「指令没人收到」和「收到了没用」）。 */
    private int orderHoldAssigned;

    /**
     * 下发一次停令：{@code steps} 为每人最多停多少步。
     *
     * <p>{@code scope} 编码：0 全员、1 奇数序号、2 偶数序号、3 已在烟里（{@code smoke>threshold}）、
     * 4 还没进烟。后两档把"停"从无序号的全体动作变成**按位置分配**的动作——
     * 这是 §50 挂账里"命令粒度"的直接检验：指挥看不见每格浓度时只能全员停，
     * 一旦允许它按浓度选人，"停"这个动作本身是否仍然亏？
     *
     * <p>位置条件在下发那一刻判定一次，不跟踪。指令是"对此刻在那里的那批人说的"，
     * 不是持续生效的规则——这与真实指挥的语义一致，也避免把停令变成第二个行为策略。
     *
     * <p>停令是**消耗式**的：每个被选中的智能体各自递减，用完即恢复行动，
     * 而不是所有人锁到同一个绝对步号。这样先到先走，不会把停令变成一次全局暂停。
     */
    public void setOrderHold(int steps, int scope, double[] smoke, double smokeThreshold) {
        setOrderHold(steps, scope, smoke, smokeThreshold, 0);
    }

    /**
     * 下发一次停令，带占空比：{@code period>0} 时每 {@code period} 步停 {@code steps} 步并循环。
     *
     * <p>占空比是对「停令为什么只会变坏」的直接检验。§50/§51 的所有停法都是**常驻**的——
     * 一旦停下就一直停到步数用完，人群在烟里积成一个静止的堵点。若把停令改成"走 N 步、
     * 停 M 步"的节拍，它就退化成一种**可下发的错峰**，与 §49 里 {@code crowdSlowdown=0.03}
     * 那种"轻度减速但绝不放弃前进"的物理错峰同构。两者的差别只剩一个：谁来决定错峰的相位。
     *
     * <p>{@code period=0} 时逐位等于既有的一次性停令，旧调用与旧实验全部不受影响。
     */
    public void setOrderHold(int steps, int scope, double[] smoke, double smokeThreshold, int period) {
        setOrderHold(steps, scope, smoke, smokeThreshold, period, 0);
    }

    /**
     * 下发一次停令，带占空比与相位。
     *
     * <p>{@code stagger=1} 时按序号把相位错开（{@code i % period}），同一时刻总有一部分人在走、
     * 一部分人停着——这才是"错峰"；{@code stagger=0} 则是全员同相的节拍式暂停。
     * 两者只差一个相位，可以直接隔离出"错峰"本身的效果。
     */
    public void setOrderHold(int steps, int scope, double[] smoke, double smokeThreshold,
                             int period, int stagger) {
        int n = records.count;
        if (orderHoldLeft == null || orderHoldLeft.length < n) {
            orderHoldLeft = new int[n];
        }
        if (orderHoldStop == null || orderHoldStop.length < n) {
            orderHoldStop = new int[n];
        }
        if (orderHoldPhase == null || orderHoldPhase.length < n) {
            orderHoldPhase = new int[n];
        }
        this.orderHoldPeriod = period < 0 ? 0 : period;
        this.orderHoldStagger = stagger > 0 ? 1 : 0;
        for (int i = 0; i < n; i++) {
            orderHoldLeft[i] = 0;
            orderHoldStop[i] = 0;
            orderHoldPhase[i] = 0;
        }
        int assigned = 0;

        // 按「通行状态」的两档：5 = 正在排队（前方一格已满），6 = 正在通行（前方未满）。
        // 与按浓度分人（3/4）的区别在于判据不是"站得脏不脏"，而是"走不动没"：
        // §53.2 里 BIM 25% 档变快 16%，机制是门口排队被打断；这两档就是把这个机制
        // 直接做成一条可下发的规则——停"能走的人"（6）等于给闸门限流，让队列排空；
        // 停"走不动的人"（5）等于让队尾先在浓烟里等着。
        if (scope == 5 || scope == 6) {
            for (int i = 0; i < n; i++) {
                if (!records.state(i).isActive()) {
                    continue;
                }
                int from = records.cellIndex[i];
                int[] df = deltaFromFacing(records.facing[i] & 7);
                int fx = grid.ix(from) + df[0];
                int fy = grid.iy(from) + df[1];
                boolean blocked = true;
                if (grid.inBounds(fx, fy)) {
                    int fi = grid.index(fx, fy);
                    blocked = records.occupancy(fi) >= capAt(fi);
                }
                boolean sel = (scope == 5) == blocked;
                if (sel) {
                    assignHold(i, steps);
                    assigned++;
                }
            }
            orderHoldAssigned = assigned;
            return;
        }

        // 按浓度的两档：以「在场者的中位数浓度」为界，把人分成"浓的一半"和"淡的一半"。
        // 用中位数而不是绝对阈值，是因为仿真里浓度量级随场景变化（m1 常见 100~300，
        // BIM 更低），固定阈值 500 会让「烟里根本没人」——第一次实测就是 0 人命中。
        // 中位数分割永远非空，且与序号半停同样是一半人，两个半停可以直接比。
        if (scope == 3 || scope == 4) {
            if (smoke == null) {
                orderHoldAssigned = 0;
                return;
            }
            int m = 0;
            double[] vals = new double[n];
            for (int i = 0; i < n; i++) {
                if (records.state(i).isActive()) {
                    vals[m++] = smoke[records.cellIndex[i]];
                }
            }
            if (m == 0) {
                orderHoldAssigned = 0;
                return;
            }
            double[] sorted = java.util.Arrays.copyOf(vals, m);
            java.util.Arrays.sort(sorted);
            double median = sorted[m / 2];
            for (int i = 0; i < n; i++) {
                if (!records.state(i).isActive()) {
                    continue;
                }
                boolean dirty = smoke[records.cellIndex[i]] > median;
                boolean sel = (scope == 3) == dirty;
                if (sel) {
                    assignHold(i, steps);
                    assigned++;
                }
            }
            orderHoldAssigned = assigned;
            return;
        }

        for (int i = 0; i < n; i++) {
            boolean sel;
            if (scope == 0) {
                sel = true;
            } else if (scope == 1) {
                sel = (i & 1) == 1;
            } else if (scope == 2) {
                sel = (i & 1) == 0;
            } else {
                sel = false;
            }
            assignHold(i, sel ? steps : 0);
            if (sel) assigned++;
        }
        orderHoldAssigned = assigned;
    }

    /** 停令的落点：一次性模式写剩余步数，占空比模式写「每周期停几步」。 */
    private void assignHold(int i, int steps) {
        int v = steps < 0 ? 0 : steps;
        if (orderHoldPeriod > 0) {
            orderHoldStop[i] = v;
            orderHoldPhase[i] = (orderHoldStagger > 0) ? (i % orderHoldPeriod) : 0;
        } else {
            orderHoldLeft[i] = v;
        }
    }

    /** 当前停令的周期长度（0 = 一次性）。 */
    public int orderHoldPeriod() {
        return orderHoldPeriod;
    }

    /** 占空比相位模式：0 = 同相，1 = 错相。 */
    public int orderHoldStagger() {
        return orderHoldStagger;
    }

    /**
     * 参数化的「停」：把停的占空比做成一个连续参数，而不是一次派发的指令。
     *
     * <p>§55 的结论是「参数型干预可复现、指令型干预在窗口内不可复现」——
     * 差别不在机制，而在指令多了一个**派发时刻**（±4 步的轮询抖动足以让剂量差 1.8 倍）。
     * 这条参数用同一个占空比机制，但周期固定、相位按序号错开、下发后逐步生效，
     * 于是它是可扫描的：同样的 40% 停，参数形式只该有一个值，指令形式却有 +48%~+194% 一串。
     *
     * <p>把它和 §49 的 {@code crowdSlowdown} 放在一起比较，还能算出「停」与「慢」的换算率：
     * 两者都是把速度乘以一个系数，区别只是"连续乘"还是"周期性地乘 0"。
     */
    public void setStopDuty(double duty) {
        double v = duty < 0.0 ? 0.0 : (duty > 1.0 ? 1.0 : duty);
        this.stopDuty = v;
        this.stopDutySteps = (int) Math.round(v * STOP_DUTY_PERIOD);
        if (stopDutySteps > 0) {
            int n = records.count;
            if (stopDutyPhase == null || stopDutyPhase.length < n) {
                int[] ph = new int[n];
                // 相位按序号错开：全员的停窗不落在同一步上。
                // 否则「40% 停」会变成「每 20 步里全员一起站 8 步」，
                // 那正是 §53 里最坏的那种形态（形成静止团块），而不是"每个人慢了两成"。
                for (int i = 0; i < n; i++) {
                    ph[i] = i % STOP_DUTY_PERIOD;
                }
                stopDutyPhase = ph;
            }
        }
    }

    /** 当前参数化停的占空比。 */
    public double stopDuty() {
        return stopDuty;
    }

    /** 本步因参数化停令原地不动的人数。 */
    public int stopDutyWaits() {
        return stopDutyWaits;
    }

    /** 累计因参数化停令停下的人·步。 */
    public long stopDutyAgentSteps() {
        return stopDutyAgentSteps;
    }

    /** 清除停令（不在本轮范围内的人也一并清零）。 */
    public void clearOrderHold() {
        if (orderHoldLeft != null) {
            for (int i = 0; i < orderHoldLeft.length; i++) {
                orderHoldLeft[i] = 0;
            }
        }
        if (orderHoldStop != null) {
            for (int i = 0; i < orderHoldStop.length; i++) {
                orderHoldStop[i] = 0;
            }
        }
        if (orderHoldPhase != null) {
            for (int i = 0; i < orderHoldPhase.length; i++) {
                orderHoldPhase[i] = 0;
            }
        }
        orderHoldPeriod = 0;
        orderHoldAssigned = 0;
    }

    /** 本步因停令原地不动的人数。 */
    public int orderHoldWaits() {
        return orderHoldWaits;
    }

    /** 累计因停令停下的人·步。 */
    public long orderHoldAgentSteps() {
        return orderHoldAgentSteps;
    }

    /** 本轮停令覆盖到的人数。 */
    public int orderHoldAssigned() {
        return orderHoldAssigned;
    }

    /**
     * 拥挤减速强度（0 = 关闭，逐位等于既有行为）。
     *
     * <p>既有模型里容量是个硬台阶：{@code occupancy < cap} 全速进，满了就完全进不去。
     * 真实疏散不是台阶——人越多越挤、越挤越慢。这条参数把台阶换成斜率：
     * 速度按前方一格的占用率线性下降。它也是「分流指挥为什么没用」的直接嫌疑：
     * 如果互相不挡路，把人分到两个门确实没有任何收益。
     */
    private double crowdSlowdown;

    /** 运行中热改拥挤减速（{@code mason.behavior.crowdSlowdown}）。 */
    public void setCrowdSlowdown(double v) {
        this.crowdSlowdown = v < 0.0 ? 0.0 : (v > 1.0 ? 1.0 : v);
    }

    /** 当前拥挤减速强度。 */
    public double crowdSlowdown() {
        return crowdSlowdown;
    }

    /** 运行中热改就地避险步数（{@code mason.behavior.holdSteps}）。 */
    public void setHoldSteps(int steps) {
        this.holdSteps = steps < 0 ? 0 : steps;
    }

    /** 本步就地等待的人数。 */
    public int holdWaits() {
        return holdWaits;
    }

    /** 累计等待的人·步。 */
    public long holdAgentSteps() {
        return holdAgentSteps;
    }

    /** 本步被拥挤减速的人数。 */
    public int crowdSteps() {
        return crowdSteps;
    }

    /** 运行中开关侧向避让（{@code mason.behavior.layers} 去掉 {@code lateral} 时置 false）。 */
    public void setLateralAvoidEnabled(boolean enabled) {
        this.lateralAvoidEnabled = enabled;
    }

    /** 打开出口通行模型（{@code -Dmason.exitflow.enabled} 生效时由模块注入）。 */
    public void setExitFlowModel(ExitFlowModel model) {
        this.exitFlow = model;
    }

    /** 当前是否启用出口通行约束（V1.1，供 manifest 自描述）。 */
    public boolean exitFlowActive() {
        return exitFlow != null;
    }

    public MovementResolver(Grid2D grid,
                            AgentRecords records,
                            int cellCapacity,
                            int maxCellsPerStep,
                            double baseSpeedCellPerSec,
                            double smokeSpeedPenalty,
                            double smokeAvoidThreshold,
                            int stuckTimeout,
                            boolean lateralAvoidEnabled) {
        this(grid, records, cellCapacity, null, maxCellsPerStep, baseSpeedCellPerSec,
             smokeSpeedPenalty, smokeAvoidThreshold, stuckTimeout, lateralAvoidEnabled);
    }

    public MovementResolver(Grid2D grid,
                            AgentRecords records,
                            int cellCapacity,
                            int[] perCellCap,
                            int maxCellsPerStep,
                            double baseSpeedCellPerSec,
                            double smokeSpeedPenalty,
                            double smokeAvoidThreshold,
                            int stuckTimeout,
                            boolean lateralAvoidEnabled) {
        this.grid = grid;
        this.records = records;
        this.cellCapacity = cellCapacity;
        this.perCellCap = perCellCap;
        this.maxCellsPerStep = maxCellsPerStep;
        this.baseSpeedMilli = (int) Math.rint(baseSpeedCellPerSec * 1000.0);
        this.smokeSpeedPenalty = smokeSpeedPenalty;
        this.smokeAvoidThreshold = smokeAvoidThreshold;
        this.stuckTimeout = stuckTimeout;
        this.lateralAvoidEnabled = lateralAvoidEnabled;
        this.lateral = new LateralAvoider(grid, cellCapacity, perCellCap);
    }

    /** V0.3b: 查 cell 容量（出口宽度覆盖优先）。 */
    private int capAt(int cell) {
        if (perCellCap != null && perCellCap[cell] > 0) return perCellCap[cell];
        return cellCapacity;
    }

    /** FR-14：动态出口变更后刷新 per-cell 容量映射（数组长度必须与网格一致）。 */
    public void updatePerCellCapacity(int[] caps) {
        this.perCellCap = caps;
        this.lateral.updatePerCellCapacity(caps);
    }

    /** Phase 3a 兼容构造：无避烟/无 stuck 判定/无侧向绕行。 */
    public MovementResolver(Grid2D grid, AgentRecords records,
                            int cellCapacity, int maxCellsPerStep,
                            double baseSpeedCellPerSec, double smokeSpeedPenalty) {
        this(grid, records, cellCapacity, maxCellsPerStep, baseSpeedCellPerSec,
             smokeSpeedPenalty, 500.0, 100, false);
    }

    public void resolve(double[] currentSmoke, double smokeAvoidThresholdOverride,
                        int step, double dt) {
        int n = records.count;
        holdWaits = 0;
        crowdSteps = 0;
        orderHoldWaits = 0;
        stopDutyWaits = 0;
        if (holdSteps > 0 && (holdStreak == null || holdStreak.length < n)) {
            holdStreak = new int[n];
        }
        if (stopDutySteps > 0 && (stopDutyPhase == null || stopDutyPhase.length < n)) {
            int[] ph = new int[n];
            if (stopDutyPhase != null) {
                System.arraycopy(stopDutyPhase, 0, ph, 0, stopDutyPhase.length);
            }
            for (int i = (stopDutyPhase == null ? 0 : stopDutyPhase.length); i < n; i++) {
                ph[i] = i % STOP_DUTY_PERIOD;
            }
            stopDutyPhase = ph;
        }
        for (int i = 0; i < n; i++) {
            AgentState st = records.state(i);
            if (!st.isActive()) continue;

            int cellIdx = records.cellIndex[i];
            double smokeHere = (currentSmoke != null) ? currentSmoke[cellIdx] : 0.0;

            // 指挥停令：优先于一切自动行为。它没有烟条件——指挥说停就停，
            // 这正是它和 holdSteps 的区别：后者是「看到烟才停」，前者是「被叫停」。
            // 参数化停（stopDuty）走同一个占空比机制，但没有派发时刻：
            // 周期固定、相位按序号错开，逐步生效，所以它可以被扫描、可以被复现。
            if (stopDutySteps > 0 && stopDutyPhase != null && i < stopDutyPhase.length) {
                int dutyPhase = stopDutyPhase[i] % STOP_DUTY_PERIOD;
                stopDutyPhase[i]++;
                if (dutyPhase < stopDutySteps) {
                    stopDutyWaits++;
                    stopDutyAgentSteps++;
                    continue;
                }
            }
            if (orderHoldPeriod > 0
                    && orderHoldStop != null && i < orderHoldStop.length && orderHoldStop[i] > 0) {
                // 占空比：只有每个周期的前 steps 步停，其余照走。相位按人各自累计，
                // 于是同一个周期长度下不同人被停的时刻并不对齐——这正是"错峰"。
                int phase = orderHoldPhase[i] % orderHoldPeriod;
                orderHoldPhase[i]++;
                if (phase < orderHoldStop[i]) {
                    orderHoldWaits++;
                    orderHoldAgentSteps++;
                    continue;
                }
            } else if (orderHoldLeft != null && i < orderHoldLeft.length && orderHoldLeft[i] > 0) {
                orderHoldLeft[i]--;
                orderHoldWaits++;
                orderHoldAgentSteps++;
                continue;
            }

            // 就地避险：前方一格过不去（烟超阈值），就不闯也不绕，原地等最多 holdSteps 步。
            // 这是唯一一个「不动」的动作；代价由剂量累积自然收取，不需要额外惩罚项。
            if (holdSteps > 0 && currentSmoke != null) {
                int[] d0 = deltaFromFacing(records.facing[i] & 7);
                int ax = grid.ix(cellIdx) + d0[0];
                int ay = grid.iy(cellIdx) + d0[1];
                boolean aheadSmoky = grid.inBounds(ax, ay)
                        && currentSmoke[grid.index(ax, ay)] > this.smokeAvoidThreshold;
                if (aheadSmoky && holdStreak[i] < holdSteps) {
                    holdStreak[i]++;
                    holdWaits++;
                    holdAgentSteps++;
                    continue;
                }
                if (!aheadSmoky && holdStreak[i] > 0) {
                    holdStreak[i] = 0;          // 前方通了，等待状态清零
                }
            }

            double smokeRatio = Math.min(1.0, smokeHere / Math.max(1e-9, this.smokeAvoidThreshold));
            int effectiveMilli = (int) Math.rint(baseSpeedMilli * (1.0 - smokeSpeedPenalty * smokeRatio));

            // 拥挤减速：容器能力不是台阶而是斜率——前方一格越满，走进去越慢。
            // 下限锁在 baseSpeed 的 1/10：没有这条下限，满占用 + 强度 1.0 会让速度归零，
            // 而容量已满时主方向本来就会被拦，两者叠加会造出无法解除的死锁。
            if (crowdSlowdown > 0.0) {
                int[] df = deltaFromFacing(records.facing[i] & 7);
                int fx = grid.ix(cellIdx) + df[0];
                int fy = grid.iy(cellIdx) + df[1];
                if (grid.inBounds(fx, fy)) {
                    int fi = grid.index(fx, fy);
                    double load = Math.min(1.0, (double) records.occupancy(fi) / Math.max(1, capAt(fi)));
                    int slowed = (int) Math.rint(effectiveMilli * (1.0 - crowdSlowdown * load));
                    effectiveMilli = Math.max(baseSpeedMilli / 10, slowed);
                    crowdSteps++;
                }
            }

            records.moveAccumulatorMilli[i] += (int) Math.rint(effectiveMilli * dt);

            int movedThisStep = 0;
            boolean blocked = false;
            int newFacing = records.facing[i] & 7;

            while (records.moveAccumulatorMilli[i] >= 1000 && movedThisStep < maxCellsPerStep) {
                int facing = newFacing;
                int[] delta = deltaFromFacing(facing);
                int curX = grid.ix(cellIdx);
                int curY = grid.iy(cellIdx);
                int nextX = curX + delta[0];
                int nextY = curY + delta[1];

                boolean mainOk = grid.inBounds(nextX, nextY)
                        && grid.isPassable(grid.index(nextX, nextY))
                        && records.occupancy(grid.index(nextX, nextY)) < capAt(grid.index(nextX, nextY))
                        && (currentSmoke == null || currentSmoke[grid.index(nextX, nextY)] <= this.smokeAvoidThreshold);
                // 出口通行模型：先过几何/容量/烟气关，最后才消费 token（不可行进时不消耗服务能力）
                if (mainOk && exitFlow != null && grid.cellTypeAt(grid.index(nextX, nextY)) == Grid2D.EXIT) {
                    mainOk = exitFlow.tryPass(grid.exitIndexAt(grid.index(nextX, nextY)), dt);
                }

                if (mainOk) {
                    int nextIdx = grid.index(nextX, nextY);
                    boolean isExit = grid.cellTypeAt(nextIdx) == Grid2D.EXIT;
                    if (isExit && exitFlow != null) {
                        // 通过即离开：不占用出口 cell，吞吐交给 ExitFlowModel 的服务率
                        records.moveAgentLeaving(i, cellIdx, nextIdx);
                        records.moveAccumulatorMilli[i] -= 1000;
                        records.setState(i, AgentState.EVACUATED);
                        records.evacuationStep[i] = step;
                        cellIdx = nextIdx;
                        break;
                    }
                    records.moveAgent(i, cellIdx, nextIdx);
                    records.moveAccumulatorMilli[i] -= 1000;
                    cellIdx = nextIdx;
                    movedThisStep++;
                    newFacing = (byte) facing;
                    if (isExit) {
                        records.setState(i, AgentState.EVACUATED);
                        records.evacuationStep[i] = step;
                        break;
                    }
                    continue;
                }

                // 主方向不可行：尝试侧向绕行（Phase 3b）
                if (lateralAvoidEnabled && movedThisStep == 0) {
                    int alt = lateral.tryAvoid(cellIdx, facing, currentSmoke,
                            this.smokeAvoidThreshold, records.occupancyByCell);
                    if (alt >= 0) {
                        int ax = grid.ix(cellIdx) + DirectionDx(alt);
                        int ay = grid.iy(cellIdx) + DirectionDy(alt);
                        int nextIdx = grid.index(ax, ay);
                        boolean altExit = grid.cellTypeAt(nextIdx) == Grid2D.EXIT;
                        if (altExit && exitFlow != null) {
                            // 侧向进入出口同样受通行模型约束
                            if (!exitFlow.tryPass(grid.exitIndexAt(nextIdx), dt)) {
                                blocked = true;
                                break;
                            }
                            records.moveAgentLeaving(i, cellIdx, nextIdx);
                            records.moveAccumulatorMilli[i] -= 1000;
                            records.setState(i, AgentState.EVACUATED);
                            records.evacuationStep[i] = step;
                            cellIdx = nextIdx;
                            break;
                        }
                        records.moveAgent(i, cellIdx, nextIdx);
                        records.moveAccumulatorMilli[i] -= 1000;
                        cellIdx = nextIdx;
                        movedThisStep++;
                        newFacing = alt;
                        if (altExit) {
                            records.setState(i, AgentState.EVACUATED);
                            records.evacuationStep[i] = step;
                            break;
                        }
                        continue;
                    }
                }

                blocked = true;
                break;
            }

            records.facing[i] = (byte) newFacing;

            if (records.state(i).isTerminal()) {
                records.waitingStreak[i] = 0;
                records.stuckCounter[i] = 0;
            } else if (blocked) {
                records.setState(i, AgentState.WAITING);
                records.waitingStreak[i]++;
                records.waitingTotal[i]++;
                // stuckCounter：cell 坐标与上一步相同才累积（§6.2.3）
                // cellIdx 已在循环中更新；若 blocked 则 cellIdx 未变
                records.stuckCounter[i]++;
                if (records.stuckCounter[i] >= stuckTimeout && records.state(i) != AgentState.STUCK) {
                    records.setState(i, AgentState.STUCK);
                }
            } else {
                if (movedThisStep > 0) {
                    records.setState(i, AgentState.MOVING);
                    records.waitingStreak[i] = 0;
                    records.stuckCounter[i] = 0;
                } else {
                    // 累加器 < 1000，原地等待
                    records.setState(i, AgentState.MOVING);
                }
            }
        }
    }

    private static int DirectionDx(int d) {
        return com.masonfire.grid.Direction.dx(d);
    }

    private static int DirectionDy(int d) {
        return com.masonfire.grid.Direction.dy(d);
    }

    private static int[] deltaFromFacing(int facing) {
        int dx, dy;
        switch (facing) {
            case 0: dx = 0; dy = -1; break;
            case 1: dx = 1; dy = -1; break;
            case 2: dx = 1; dy = 0;  break;
            case 3: dx = 1; dy = 1;  break;
            case 4: dx = 0; dy = 1;  break;
            case 5: dx = -1; dy = 1; break;
            case 6: dx = -1; dy = 0; break;
            case 7: dx = -1; dy = -1; break;
            default: throw new IllegalStateException("bad facing " + facing);
        }
        return new int[]{dx, dy};
    }
}
