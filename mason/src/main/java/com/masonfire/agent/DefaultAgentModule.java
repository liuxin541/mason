package com.masonfire.agent;

import com.masonfire.spi.AgentOutput;
import com.masonfire.spi.AgentModuleConfig;

import com.masonfire.field.FlowFieldSet;
import com.masonfire.field.FlowFieldRecomputeTrigger;
import com.masonfire.field.ExitFlowModel;

import com.masonfire.config.ConfigException;
import com.masonfire.config.ScenarioConfig;
import com.masonfire.config.SimException;
import com.masonfire.core.SimContext;
import com.masonfire.spi.AgentContext;
import com.masonfire.grid.Grid2D;

/**
 * V0.3 默认智能体模块。
 *
 * <p>组装：SpawnPlacer + AgentRecords + FlowFieldSet + ExitChooser（含 CrowdField）+
 * HerdingDecider + MovementResolver（含侧向避烟、stuck、烟气暴露）+ RescueDirector（FR-15）。
 *
 * <p>每步：
 * <ol>
 *   <li>出口集合版本变化（FR-14 动态出口）→ 重算本地流场 + 刷新 per-cell 容量；</li>
 *   <li>L1/L3 流场重算判断；</li>
 *   <li>预算 CrowdField（occupancy/cellCapacity）；</li>
 *   <li>救援队推进（进入/搜索/引导），引导的指定出口优先于 F/S/C 评分；</li>
 *   <li>每 agent：指定出口 → HerdingDecider → ExitChooser 选出口 → 设 facing；</li>
 *   <li>MovementResolver 串行移动；</li>
 *   <li>烟气暴露累积；smokeExposure ≥ incapacitationSmokeDose → INCAPACITATED。</li>
 * </ol>
 */
public class DefaultAgentModule implements AgentModule {

    public static final String ID = "default";
    public static final String VERSION = "0.3.2";

    /** 策略零件（层）标识：可多选组合，面板勾选即生效，顺序固定不参与语义。 */
    public static final String LAYER_HERDING = "herding";
    public static final String LAYER_LATERAL = "lateral";
    public static final String LAYER_RESCUE = "rescue";
    /** 多层组合参数的键（面板只认这一条，值是逗号分隔的子集）。 */
    public static final String KEY_LAYERS = "mason.behavior.layers";
    /** 从众容忍度的键。 */
    public static final String KEY_HERDING_MARGIN = "mason.behavior.herdingMargin";
    /** 承诺期的键：换完出口后多少步内不再改口。 */
    public static final String KEY_COMMIT_STEPS = "mason.behavior.commitSteps";
    /**
     * 承诺期提前解除阈值的键。
     *
     * <p>承诺期的语义是「路已走了一半、不愿折返」，它是按时钟算的；但一条消息值不值得
     * 让人折返，本质上看的是「新口比旧口好多少」。这个参数把承诺期从「按时钟锁定」
     * 改成「按评分优势锁定」：冷却期内如果新口的 F/S/C 评分比旧口优出该阈值，就允许
     * 提前改口。0=永不提前解除（与只有 {@link #KEY_COMMIT_STEPS} 时逐位一致）。
     */
    public static final String KEY_COMMIT_RELEASE = "mason.behavior.commitRelease";
    /**
     * 权威信任度的键。
     *
     * <p>指挥广播只改变了「我要去哪」，没有改变「我认为那条路有多危险」，于是一到评分环节
     * 就被 F/S/C 打回来——这正是「广播到远净口反而 +69%」的机制。这个参数把「去哪儿」
     * 换成「我信多少」：值越大，允许被指定的出口在评分上比自算最优差得越多，等价于
     * 把广播从「改目标」升级成「改信念」。0=只信自己的评分（默认，逐位不变）。
     */
    public static final String KEY_AUTHORITY = "mason.behavior.authorityStrength";
    /**
     * 就地避险步数的键：前进方向被烟挡住时，允许原地等待多久（0 = 关闭）。
     *
     * <p>此前所有机制都在决定「往哪走」，这一条决定「走不走」。它是疏散里唯一一个
     * 不移动的动作，也是「时间站在我这边」这个假设的可证伪入口——等待不花别的成本，
     * 只按真值收剂量。
     */
    public static final String KEY_HOLD_STEPS = "mason.behavior.holdSteps";
    /** 拥挤减速强度（0-1，默认 0）。 */
    public static final String KEY_CROWD_SLOWDOWN = "mason.behavior.crowdSlowdown";
    public static final String KEY_STOP_DUTY = "mason.behavior.stopDuty";
    /**
     * 面板展示用的默认层组合（框架能力全集）。
     *
     * <p>注意：真正运行时的初值由场景 JSON 的原开关决定（见 {@link #init}），
     * 这里只是未 init 实例上 {@code optionSpecs()} 的占位，避免面板首帧显示空白。
     */
    public static final String DEFAULT_LAYERS = LAYER_HERDING + "," + LAYER_LATERAL + "," + LAYER_RESCUE;

    private Grid2D grid;
    private AgentRecords records;
    private MovementResolver mover;
    private ScenarioConfig fullCfg;
    private FlowFieldSet fieldSet;
    private ExitChooser exitChooser;
    private CrowdField crowd;
    private HerdingDecider herding;
    private FlowFieldRecomputeTrigger trigger;
    private RescueDirector rescue;
    private int cellCapacity;
    private double smokeAvoidThreshold;
    private int rerouteCooldown;
    private int emergencyRecomputeThreshold;
    private boolean waitingResetOnRecompute;
    private double incapacitationDose;
    private int step;
    /** 出口宽度 → per-cell 容量（FR-14 动态出口变更后重建）。 */
    private int[] perCellCap;
    /** 已消费的出口集合版本（见 {@link SimContext#exitSetVersion}）。 */
    private int consumedExitVersion;
    /** 已写出 agent_evacuated 事件的 Agent（避免重复事件）。 */
    private boolean[] evacuatedEventSent;
    /** 拥堵峰值统计（§9 congestion_density）：本步计数 / 峰值 / 本步占用 cell 列表。 */
    private int[] stepCellCount;
    private int[] peakActiveByCell;
    private int[] touchedCells;
    /**
     * 当前启用的策略零件（多选）：{@link #LAYER_HERDING} / {@link #LAYER_LATERAL} /
     * {@link #LAYER_RESCUE}。
     *
     * <p>初值由场景 JSON 的原开关推出（{@code herdingWeight>0}、{@code lateralAvoidEnabled}、
     * {@code rescue.maxTeams>0}、{@code smokePenaltyWeight>0}），因此不开面板时行为逐位不变；
     * 面板可用 {@link #KEY_LAYERS} 一次性改成任意子集。
     */
    private final java.util.LinkedHashSet<String> layers = new java.util.LinkedHashSet<String>();
    /**
     * 从众的「容忍度」：跟随多数出口时允许多大的评分劣势。
     *
     * <p>0（默认）= 只有多数出口评分不劣于最优时才跟随——即"从众不改变结论，只在与最优打平时生效"，
     * 这保持了无参数时的既有行为。调大后才可能出现"为了随大流走更差的口"，正是要观察的风险。
     */
    private double herdingMargin = 0.0;
    /** 承诺期（step）：改口冷却，0 = 随时可改（默认，逐位等于既有行为）。 */
    private int commitSteps = 0;
    /** agent → 距上次改口的步数。 */
    private int[] stepsSinceChoose;
    /** 承诺期拦下的改选次数（观测）。 */
    private int commitHolds;
    /** 承诺期提前解除阈值（评分单位），0 = 永不提前解除。 */
    private double commitRelease = 0.0;
    /** 冷却期内被评分优势提前放行的改选次数（观测）。 */
    private int commitReleases;
    /** 冷却期内评分算不出来（NaN）而没能提前放行的次数（观测，用于区分「阈值太大」与「没数据」）。 */
    private int commitReleaseNaNs;
    /** 权威信任度（0..1），0 = 只信自己的评分。 */
    private double authorityStrength = 0.0;
    /** 就地避险步数（0 = 关闭），热改时同步给 {@link MovementResolver}。 */
    private int holdSteps = 0;
    /** 已消费的停令版本号（-1 = 从未消费）。 */
    private int consumedOrderHoldVersion = -1;
    /** 拥挤减速强度：0=关闭（默认，逐位不变）。 */
    private double crowdSlowdown = 0.0;
    /** 参数化停的占空比：0=关闭（默认，逐位不变）。 */
    private double stopDuty = 0.0;
    /** 信任度换算成评分容忍度的尺度（评分是 α·F+β·S+γ·C 的归一化和，2.0 已足以压过任何差值）。 */
    private static final double AUTHORITY_MARGIN_SCALE = 2.0;
    /** 因信任权威而采纳「评分上更差」的出口的次数（观测）。 */
    private int authorityOverrides;

    @Override
    public String id() { return ID; }

    @Override
    public String version() { return VERSION; }

    // ---------------------------------------------------------------- 策略零件（多选）

    /** 该层是否启用；未知层名返回 false。 */
    protected boolean layerOn(String layer) {
        return layers.contains(layer);
    }

    /** 当前启用的层（逗号分隔，按声明顺序），供热改回报与面板回显。 */
    public String layersCsv() {
        StringBuilder sb = new StringBuilder();
        for (String l : layers) {
            if (sb.length() > 0) {
                sb.append(',');
            }
            sb.append(l);
        }
        return sb.toString();
    }

    /**
     * 整表替换启用的层；未知层名忽略（{@link AgentOptionSpec#check} 已在校验层拦下非法值，
     * 这里忽略未知名是为了不让 {@code -D} 手误把整个 run 打挂）。
     */
    protected void setLayers(String csv) {
        layers.clear();
        if (csv == null) {
            return;
        }
        for (String s : csv.split(",")) {
            String t = s.trim();
            if (LAYER_HERDING.equals(t) || LAYER_LATERAL.equals(t)
                    || LAYER_RESCUE.equals(t)) {
                layers.add(t);
            }
        }
    }

    /**
     * 把层的开关推到只认布尔的组件上。
     *
     * <p>侧向避让在 {@link MovementResolver} 构造时是 final 字段，所以这里额外推到 setter；
     * 其余层在每步判断处直接读 {@link #layerOn(String)}。
     */
    private void applyLayerSwitches() {
        if (mover != null) {
            mover.setLateralAvoidEnabled(layerOn(LAYER_LATERAL));
        }
    }

    /** 策略零件清单（面板多选）；子类追加自己的项时用 {@code super.optionSpecs()} 起头。 */
    @Override
    public java.util.List<AgentOptionSpec> optionSpecs() {
        java.util.List<AgentOptionSpec> out = new java.util.ArrayList<AgentOptionSpec>();
        out.add(AgentOptionSpec.ofLayerHot(KEY_LAYERS, DEFAULT_LAYERS,
                LAYER_HERDING + "=从众跟随,"
                        + LAYER_LATERAL + "=侧向避让,"
                        + LAYER_RESCUE + "=救援引导",
                "行为策略零件（多选）",
                "勾选即组合生效：从众改出口选择、侧向避让改移动受阻时的尝试、救援引导改指定出口。全不选=只剩 F/S/C 评分，是最素的行为基线。默认值取场景 JSON 原开关，运行中以面板与 moduleInfo 为准"));
        out.add(AgentOptionSpec.ofDoubleHot(KEY_HERDING_MARGIN, "0", "0", "2", "",
                "从众的容忍度",
                "跟随多数出口时允许多大的评分劣势。0=只有不劣于最优才跟随（默认，从众不改变结论）；调大才会出现「为了随大流走更差的口」，用来观察从众的风险"));
        out.add(AgentOptionSpec.ofIntHot(KEY_COMMIT_STEPS, "0", "0", "200", "step",
                "承诺期（改口冷却）",
                "换完出口后这么多步内不再改口。0=随时可改（默认，逐位不变）。调大即模拟「路已走了一半、不愿折返」，用来量任何一条消息的有效期究竟有多短"));
        out.add(AgentOptionSpec.ofDoubleHot(KEY_COMMIT_RELEASE, "0", "0", "1", "",
                "承诺可提前解除的评分优势",
                "冷却期内，若新出口的 F/S/C 评分比旧出口优出这个量，就允许立刻改口。0=一律等满承诺期（默认）。它把承诺期从「按时钟锁定」改成「按信息强度锁定」——早到的正确消息之所以白费，正是因为在冷却期里它没有这条通道"));
        out.add(AgentOptionSpec.ofDoubleHot(KEY_AUTHORITY, "0", "0", "1", "",
                "指挥广播的信任度",
                "被指定的出口允许比自算最优差多少（0=完全不信，只把它当建议却仍在评分里被推翻；1=完全信任，指定即执行）。这是「广播无效」与「广播生效」之间的唯一开关：它决定消息是只改目标，还是连信念一起改"));
        out.add(AgentOptionSpec.ofIntHot(KEY_HOLD_STEPS, "0", "0", "30", "step",
                "就地避险（原地等待）",
                "前方一格被烟挡住时，不闯也不绕，原地等最多这么多步。0=关闭（默认，逐位不变）。它是唯一一个「不动」的动作：等不等于安全，取决于烟在扩散还是在消散——这条参数就是把这个问题问出来"));
        out.add(AgentOptionSpec.ofDoubleHot(KEY_CROWD_SLOWDOWN, "0", "0", "1", "",
                "拥挤减速强度",
                "速度按前方一格的占用率线性下降：0=容量仍是硬台阶（默认，逐位不变），1=占满即降到原速的十分之一。真实疏散里人挡人，这条参数把「互相挡路」这个物理事实接进模型——也是判断「分流指挥是否有用」的前置条件：若人不互相挡路，把人群分到两个门确实不该有收益"));
        out.add(AgentOptionSpec.ofDoubleHot(KEY_STOP_DUTY, "0", "0", "1", "",
                "参数化停（占空比）",
                "把「停」做成连续参数：每 20 步里停这么比例的时间，相位按序号错开，下发即逐步生效。0=关闭（默认，逐位不变）。它与 /hold 的占空比是同一个机制，唯一区别是没有派发时刻——这正是 §55 的结论：指令型干预在窗口内被 ±4 步抖动放大 1.8 倍，参数型不会，所以这条是唯一能把「停」画成一条可复现曲线的形式"));
        return out;
    }

    @Override
    public boolean applyOption(String key, String value) {
        if (KEY_LAYERS.equals(key)) {
            setLayers(value);
            applyLayerSwitches();
            return true;
        }
        if (KEY_HERDING_MARGIN.equals(key)) {
            try {
                double v = Double.parseDouble(value.trim());
                herdingMargin = v < 0.0 ? 0.0 : (v > 2.0 ? 2.0 : v);
                return true;
            } catch (RuntimeException e) {
                return false;
            }
        }
        if (KEY_COMMIT_STEPS.equals(key)) {
            try {
                int v = Integer.parseInt(value.trim());
                commitSteps = v < 0 ? 0 : (v > 200 ? 200 : v);
                return true;
            } catch (RuntimeException e) {
                return false;
            }
        }
        if (KEY_COMMIT_RELEASE.equals(key)) {
            try {
                double v = Double.parseDouble(value.trim());
                commitRelease = v < 0.0 ? 0.0 : (v > 1.0 ? 1.0 : v);
                return true;
            } catch (RuntimeException e) {
                return false;
            }
        }
        if (KEY_AUTHORITY.equals(key)) {
            try {
                double v = Double.parseDouble(value.trim());
                authorityStrength = v < 0.0 ? 0.0 : (v > 1.0 ? 1.0 : v);
                return true;
            } catch (RuntimeException e) {
                return false;
            }
        }
        if (KEY_HOLD_STEPS.equals(key)) {
            try {
                int v = Integer.parseInt(value.trim());
                holdSteps = v < 0 ? 0 : (v > 30 ? 30 : v);
                if (mover != null) {
                    mover.setHoldSteps(holdSteps);
                }
                return true;
            } catch (RuntimeException e) {
                return false;
            }
        }
        if (KEY_STOP_DUTY.equals(key)) {
            try {
                double v = Double.parseDouble(value.trim());
                stopDuty = v < 0.0 ? 0.0 : (v > 1.0 ? 1.0 : v);
                if (mover != null) {
                    mover.setStopDuty(stopDuty);
                }
                return true;
            } catch (RuntimeException e) {
                return false;
            }
        }
        if (KEY_CROWD_SLOWDOWN.equals(key)) {
            try {
                double v = Double.parseDouble(value.trim());
                crowdSlowdown = v < 0.0 ? 0.0 : (v > 1.0 ? 1.0 : v);
                if (mover != null) {
                    mover.setCrowdSlowdown(crowdSlowdown);
                }
                return true;
            } catch (RuntimeException e) {
                return false;
            }
        }
        return false;
    }

    @Override
    public String optionValue(String key) {
        if (KEY_LAYERS.equals(key)) {
            return layersCsv();
        }
        if (KEY_HERDING_MARGIN.equals(key)) {
            return herdingMargin == Math.rint(herdingMargin)
                    ? String.valueOf((long) herdingMargin) : String.valueOf(herdingMargin);
        }
        if (KEY_COMMIT_STEPS.equals(key)) {
            return String.valueOf(commitSteps);
        }
        if (KEY_COMMIT_RELEASE.equals(key)) {
            return commitRelease == Math.rint(commitRelease)
                    ? String.valueOf((long) commitRelease) : String.valueOf(commitRelease);
        }
        if (KEY_AUTHORITY.equals(key)) {
            return authorityStrength == Math.rint(authorityStrength)
                    ? String.valueOf((long) authorityStrength) : String.valueOf(authorityStrength);
        }
        if (KEY_HOLD_STEPS.equals(key)) {
            return String.valueOf(holdSteps);
        }
        if (KEY_STOP_DUTY.equals(key)) {
            return stopDuty == Math.rint(stopDuty)
                    ? String.valueOf((long) stopDuty) : String.valueOf(stopDuty);
        }
        if (KEY_CROWD_SLOWDOWN.equals(key)) {
            return crowdSlowdown == Math.rint(crowdSlowdown)
                    ? String.valueOf((long) crowdSlowdown) : String.valueOf(crowdSlowdown);
        }
        return null;
    }

    /** 面板回显用：当前启用的策略零件（逗号分隔）。 */
    @Override
    public java.util.Map<String, Object> moduleInfo() {
        java.util.Map<String, Object> m = new java.util.LinkedHashMap<String, Object>();
        m.put("behaviorLayers", layersCsv());
        m.put("herdingMargin", herdingMargin);
        m.put("commitSteps", commitSteps);
        m.put("commitHolds", commitHolds);
        m.put("commitRelease", commitRelease);
        m.put("commitReleases", commitReleases);
        m.put("commitReleaseNaNs", commitReleaseNaNs);
        m.put("authorityStrength", authorityStrength);
        m.put("authorityOverrides", authorityOverrides);
        m.put("holdSteps", holdSteps);
        m.put("crowdSlowdown", crowdSlowdown);
        m.put("stopDuty", stopDuty);
        if (mover != null) {
            m.put("holdWaits", mover.holdWaits());
            m.put("holdAgentSteps", mover.holdAgentSteps());
            m.put("crowdSteps", mover.crowdSteps());
            m.put("stopDutyWaits", mover.stopDutyWaits());
            m.put("stopDutyAgentSteps", mover.stopDutyAgentSteps());
            m.put("orderHoldWaits", mover.orderHoldWaits());
            m.put("orderHoldAgentSteps", mover.orderHoldAgentSteps());
            m.put("orderHoldAssigned", mover.orderHoldAssigned());
            m.put("orderHoldPeriod", mover.orderHoldPeriod());
            m.put("orderHoldStagger", mover.orderHoldStagger());
        }
        return m;
    }

    /** 运行期选项优先，其次 {@code -D}；都没有返回 null。 */
    private static String prop(SimContext ctx, String key) {
        if (ctx != null && ctx.agentOptions != null) {
            String v = ctx.agentOptions.get(key);
            if (v != null) {
                return v;
            }
        }
        return System.getProperty(key);
    }

    @Override
    public void init(AgentModuleConfig cfg, SimContext ctx) throws ConfigException, SimException {
        this.grid = ctx.grid;
        this.fullCfg = ctx.config;
        this.cellCapacity = cfg.behavior.cellCapacity;
        this.smokeAvoidThreshold = cfg.behavior.smokeAvoidThreshold;
        this.rerouteCooldown = cfg.behavior.rerouteCooldown;
        this.emergencyRecomputeThreshold = cfg.pathing.emergencyRecomputeThreshold;
        this.waitingResetOnRecompute = cfg.behavior.waitingResetOnRecompute;
        this.incapacitationDose = cfg.behavior.incapacitationSmokeDose;

        int count = cfg.agents.count;
        int[] cells = SpawnPlacer.place(
                grid, count, cfg.agents.spawnMode, cfg.agents.spawnCells,
                ctx.spawnSeed, cellCapacity);

        this.records = new AgentRecords(count, grid.size());
        this.stepsSinceChoose = new int[count];
        this.evacuatedEventSent = new boolean[count];
        this.stepCellCount = new int[grid.size()];
        this.peakActiveByCell = new int[grid.size()];
        this.touchedCells = new int[grid.size()];
        for (int i = 0; i < count; i++) {
            records.cellIndex[i] = cells[i];
            records.occupy(cells[i]);
            records.facing[i] = (byte) initialFacing(grid, cells[i], cfg.exits);
        }

        double[] smoke0 = ctx.smoke.field();
        this.fieldSet = new FlowFieldSet(grid, ctx.config, smoke0, 0);
        this.exitChooser = new ExitChooser(
                cfg.pathing.flowCostWeight,
                cfg.pathing.smokeExposureWeight,
                cfg.pathing.crowdWeight,
                cfg.pathing.exitCostEpsilon,
                cfg.behavior.incapacitationSmokeDose,
                ctx.dt);
        this.crowd = new CrowdField(grid, cellCapacity);
        this.exitChooser.setCrowdField(crowd);
        this.herding = new HerdingDecider(grid, records,
                cfg.behavior.herdingRadius,
                cfg.behavior.herdingMinNeighbors,
                cfg.behavior.herdingWeight,
                ctx.spawnSeed ^ 0x48455244L); // "HERD" 派生
        this.trigger = new FlowFieldRecomputeTrigger(
                cfg.pathing.recomputeInterval,
                cfg.behavior.smokeBlockThreshold);

        this.perCellCap = buildPerCellCap(fullCfg, grid.size());

        this.mover = new MovementResolver(
                grid, records,
                cellCapacity, perCellCap,
                cfg.behavior.maxCellsPerStep,
                cfg.behavior.baseSpeed,
                cfg.behavior.smokeSpeedPenalty,
                cfg.behavior.smokeAvoidThreshold,
                cfg.behavior.stuckTimeout,
                cfg.behavior.lateralAvoidEnabled);

        // V1.1 候选能力：出口通行模型（默认关闭，关闭时 V1.0 行为逐位不变）
        if (ExitFlowModel.enabledBySystem()) {
            this.mover.setExitFlowModel(new ExitFlowModel(buildExitWidths(fullCfg, grid), ExitFlowModel.specificFlowFromSystem()));
        }

        // FR-15：救援队（maxTeams=0 时为禁用占位，不产生任何状态）
        ScenarioConfig.Rescue rescueCfg = fullCfg.rescue != null ? fullCfg.rescue : new ScenarioConfig.Rescue();
        this.rescue = new RescueDirector(grid, rescueCfg, records);
        ctx.agentView = new AgentView();

        // 策略零件默认值 = 场景 JSON 的原开关：不开面板时行为逐位不变
        layers.clear();
        if (cfg.behavior.herdingWeight > 0.0) {
            layers.add(LAYER_HERDING);
        }
        if (cfg.behavior.lateralAvoidEnabled) {
            layers.add(LAYER_LATERAL);
        }
        if (rescueCfg.maxTeams > 0) {
            layers.add(LAYER_RESCUE);
        }
        String declaredLayers = prop(ctx, KEY_LAYERS);
        if (declaredLayers != null) {
            setLayers(declaredLayers);
        }
        String declaredMargin = prop(ctx, KEY_HERDING_MARGIN);
        if (declaredMargin != null) {
            applyOption(KEY_HERDING_MARGIN, declaredMargin);
        }
        String declaredCommit = prop(ctx, KEY_COMMIT_STEPS);
        if (declaredCommit != null) {
            applyOption(KEY_COMMIT_STEPS, declaredCommit);
        }
        String declaredRelease = prop(ctx, KEY_COMMIT_RELEASE);
        if (declaredRelease != null) {
            applyOption(KEY_COMMIT_RELEASE, declaredRelease);
        }
        String declaredAuthority = prop(ctx, KEY_AUTHORITY);
        if (declaredAuthority != null) {
            applyOption(KEY_AUTHORITY, declaredAuthority);
        }
        String declaredCrowd = prop(ctx, KEY_CROWD_SLOWDOWN);
        if (declaredCrowd != null) {
            applyOption(KEY_CROWD_SLOWDOWN, declaredCrowd);
        }
        String declaredHold = prop(ctx, KEY_HOLD_STEPS);
        if (declaredHold != null) {
            applyOption(KEY_HOLD_STEPS, declaredHold);
        }
        String declaredStopDuty = prop(ctx, KEY_STOP_DUTY);
        if (declaredStopDuty != null) {
            applyOption(KEY_STOP_DUTY, declaredStopDuty);
        }
        applyLayerSwitches();

        this.consumedExitVersion = ctx.exitSetVersion;

        assignExits();
        crowd.rebuildPaths(fieldSet);
    }

    /**
     * 按出口序号汇总出口宽度（米），供 {@link ExitFlowModel} 计算服务率。
     *
     * <p>出口序号来自 {@code Grid2D.exitIndexAt}，与 {@code FlowFieldSet} 的出口下标一致；
     * 宽度按 exitId 从场景定义取（BIM 派生出口由 ConfigLoader 在加载期补成 1.0 m 的门宽）。
     */
    private double[] buildExitWidths(ScenarioConfig cfg, Grid2D g) {
        java.util.Map<String, Double> byId = new java.util.HashMap<String, Double>();
        if (cfg.exits != null) {
            for (ScenarioConfig.Exit ex : cfg.exits) {
                byId.put(ex.exitId, ex.width);
            }
        }
        int maxIdx = -1;
        for (int c = 0; c < g.size(); c++) {
            int idx = g.exitIndexAt(c);
            if (idx > maxIdx) {
                maxIdx = idx;
            }
        }
        double[] widths = new double[Math.max(1, maxIdx + 1)];
        for (int c = 0; c < g.size(); c++) {
            int idx = g.exitIndexAt(c);
            if (idx < 0 || idx >= widths.length) {
                continue;
            }
            String id = g.exitIdAt(c);
            Double w = (id != null) ? byId.get(id) : null;
            if (w != null && w > 0) {
                widths[idx] = w;
            }
        }
        return widths;
    }

    /** 出口宽度 → per-cell 容量（每 0.5m 宽容 1 人，下限全局值）。动态出口追加后可重建。 */    private int[] buildPerCellCap(ScenarioConfig cfg, int gridSize) {
        int[] cap = new int[gridSize];
        if (cfg.exits == null) {
            return cap;
        }
        for (ScenarioConfig.Exit ex : cfg.exits) {
            int c = Math.max(cellCapacity, (int) Math.round(ex.width / 0.5));
            if (ex.cells != null) {
                for (int[] xy : ex.cells) {
                    cap[grid.index(xy[0], xy[1])] = c;
                }
            }
        }
        return cap;
    }

    private void recomputeFieldSet(double[] smoke, int step) {
        fieldSet = new FlowFieldSet(grid, fullCfg, smoke, step);
        trigger.onRecomputed();
        crowd.rebuildPaths(fieldSet);
        if (waitingResetOnRecompute) {
            for (int i = 0; i < records.count; i++) records.waitingStreak[i] = 0;
        }
        onFieldSetRecomputed(smoke, step);
    }

    /**
     * 子类扩展点：共享流场重算完成后调用（默认空实现）。
     *
     * <p>给"每人一张场"的模块用：它们要按各自的认知烟场重建自己的那一份。
     * default 与既有模块不覆写，数值逐位不变。
     */
    protected void onFieldSetRecomputed(double[] smoke, int step) {
        // 默认只有一张共享场，无需额外重建
    }

    /**
     * 某个 agent 决策用的流场。默认返回共享的那一张 —— 既有模块因此逐位不变。
     *
     * <p>为什么要按 agent 取：路径代价只喂一张烟场时，"谁知道什么"永远无法分叉，
     * 剂量差异必然为 0。要让非全知真正成立，流场必须能按 agent 的认知拆开。
     */
    protected FlowFieldSet flowFor(int agent) {
        return fieldSet;
    }

    /**
     * 决策（路径代价 / 避烟）要用的烟场。
     *
     * <p>默认就是内核真值——所有已有模块的数值因此逐位不变。部分可观测子类
     * （{@link PerceptionAgentModule}）可以返回"人群共同认知"的那张场，
     * 让看不见的烟不参与判断；剂量累积始终走真值，两者不能混。
     */
    protected double[] planningSmoke(SimContext ctx, double[] truth) {
        return truth;
    }

    @Override
    public void step(SimContext ctx, double dt) throws SimException {
        // 与内核步号对齐：事件 step 字段必须单调（§7.4），否则下游按 step 排序会错位
        this.step = ctx.step;
        double time = ctx.time;
        double[] truth = ctx.smoke.field();
        // 决策用（可能是"只知道自己看见过的烟"），剂量用真值
        double[] smoke = planningSmoke(ctx, truth);

        // FR-14：设施改变出口集合 → 重算本地流场并刷新出口派生量
        if (ctx.exitSetVersion != consumedExitVersion) {
            consumedExitVersion = ctx.exitSetVersion;
            this.perCellCap = buildPerCellCap(fullCfg, grid.size());
            mover.updatePerCellCapacity(perCellCap);
            if (ExitFlowModel.enabledBySystem()) {
                // 出口集合变了：重建通行模型（宽度表随之刷新，token 归零）
                mover.setExitFlowModel(new ExitFlowModel(
                        buildExitWidths(fullCfg, grid), ExitFlowModel.specificFlowFromSystem()));
            }
            recomputeFieldSet(smoke, step);
        }

        if (trigger.shouldRecompute(step, smoke)) {
            recomputeFieldSet(smoke, step);
        }

        // 指挥停令：只在版本号变化时下发一次，避免每步重填（也避免把「已消耗」冲掉）
        if (ctx.orderHoldVersion != consumedOrderHoldVersion) {
            consumedOrderHoldVersion = ctx.orderHoldVersion;
            if (ctx.orderHoldSteps > 0) {
                // 位置条件用真值（指挥看得见火场），不用每个 agent 自己的认知烟场
                mover.setOrderHold(ctx.orderHoldSteps, ctx.orderHoldScope, truth,
                        smokeAvoidThreshold, ctx.orderHoldPeriod, ctx.orderHoldStagger);
            } else {
                mover.clearOrderHold();
            }
        }

        int stuckWaiters = 0;
        for (int i = 0; i < records.count; i++) {
            AgentState st = records.state(i);
            if (st.isActive() && records.waitingStreak[i] >= rerouteCooldown) stuckWaiters++;
        }
        if (stuckWaiters >= emergencyRecomputeThreshold) {
            recomputeFieldSet(smoke, step);
        }

        // V0.3b：预算拥堵场 + 每步刷新路径平均 C(e)
        crowd.update(records.occupancyByCell);
        crowd.rebuildPaths(fieldSet);

        // FR-15：救援队推进（须在 assignExits 之前，本步引导即时生效）
        rescue.step(ctx, step, time, fieldSet);

        assignExits();
        afterExitAssignment(step);

        mover.resolve(smoke, smokeAvoidThreshold, step, dt);

        // FR-09 / §7.4：疏散事件（首次进入出口 cell 的那一刻）
        for (int i = 0; i < records.count; i++) {
            if (!evacuatedEventSent[i] && records.state(i) == AgentState.EVACUATED) {
                evacuatedEventSent[i] = true;
                int cell = records.cellIndex[i];
                java.util.Map<String, Object> extras = new java.util.LinkedHashMap<String, Object>();
                extras.put("agentId", AgentRecords.agentId(i));
                extras.put("cell", new int[]{grid.ix(cell), grid.iy(cell)});
                String exitId = grid.exitIdAt(cell);
                if (exitId != null) {
                    extras.put("exitId", exitId);
                }
                ctx.runWriter.addEvent("agent_evacuated", step, time, extras);
            }
        }

        // 烟气暴露 + incapacitated
        for (int i = 0; i < records.count; i++) {
            AgentState st = records.state(i);
            if (st.isActive()) {
                records.smokeExposure[i] += truth[records.cellIndex[i]] * dt;
                if (records.smokeExposure[i] >= incapacitationDose) {
                    records.setState(i, AgentState.INCAPACITATED);
                }
            }
        }

        updateCongestionPeak();
    }

    private void assignExits() {
        for (int i = 0; i < records.count; i++) {
            AgentState st = records.state(i);
            if (!st.isActive()) continue;
            int cell = records.cellIndex[i];
            short before = records.chosenExit[i];

            // FR-15 AC-15-05：被引导 Agent 的指定出口优先于 F/S/C 评分
            // 策略零件：勾掉「救援引导」= 救援队只负责搜救，不再指定出口
            int guideExit = layerOn(LAYER_RESCUE) ? rescue.guideExitFor(i) : -1;
            if (guideExit >= 0 && step <= rescue.guideUntilStepFor(i) && guideExit < flowFor(i).exitCount()) {
                int gd = flowFor(i).field(guideExit).directionAt(cell);
                if (gd >= 0) {
                    records.chosenExit[i] = (short) guideExit;
                    records.facing[i] = (byte) gd;
                    countReroute(i, before);
                    continue;
                }
            }

            // 从众（策略零件）：概率化得到一个「倾向出口」，但它只是偏好，必须过出口评分的
            // 偏好校验才生效——原来的写法直接写 chosenExit，紧接着被下面的 choose() 覆盖，
            // 等于只在「无可行出口」时才留下痕迹（§37.3 实测到的名义层）。
            int herdExit = -1;
            if (layerOn(LAYER_HERDING)) {
                herdExit = herding.decide(i);
                if (herdExit >= 0) {
                    records.chosenExit[i] = (short) herdExit;   // 先声明选择，供邻居本步统计
                }
            }

            int chosen;
            int pref = preferredExitFor(i, cell);
            double prefMargin = preferenceMargin();
            boolean authorityPref = pref >= 0 && authorityStrength > 0.0;
            if (authorityPref) {
                double am = authorityStrength * AUTHORITY_MARGIN_SCALE;
                if (am > prefMargin) prefMargin = am;
            }
            if (pref < 0 && herdExit >= 0) {
                pref = herdExit;          // 显式偏好（指挥广播/知识传播）优先于从众
                prefMargin = herdingMargin;
            }
            int mask = candidateExitMask(i, cell);
            FlowFieldSet myFlow = flowFor(i);
            if (mask != -1) {
                chosen = exitChooser.choose(myFlow, cell, pref, prefMargin, mask);
            } else if (pref >= 0) {
                chosen = exitChooser.choose(myFlow, cell, pref, prefMargin);
            } else {
                chosen = exitChooser.choose(myFlow, cell);
            }
            // 承诺期：刚定下的口，头 commitSteps 步内不因别人的消息或更优评分而改口。
            // 前提是旧口仍然可达——门被烟封死了还硬撑，等于原地不动。
            // commitRelease > 0 时改为「按信息强度解锁」：新口的 F/S/C 评分比旧口优出阈值
            // 才提前放行，否则仍然等满冷却期。0 时逐位等于纯时钟承诺期。
            if (chosen >= 0 && before >= 0 && chosen != before && commitSteps > 0
                    && stepsSinceChoose != null && stepsSinceChoose[i] < commitSteps
                    && before < myFlow.exitCount()
                    && myFlow.field(before).isReachable(cell)) {
                boolean release = false;
                if (authorityPref) {
                    // 信任权威：被指定的口在冷却期内也能改过去。承诺期防的是「自己摇摆」，
                    // 不是防上级改主意——把两者混为一谈，就会出现「广播已采纳 4764 步、
                    // 却仍被按回 576 次」这种自相矛盾的状态。
                    release = true;
                } else if (commitRelease > 0.0) {
                    double scoreOld = exitChooser.scoreOf(myFlow, cell, before);
                    double scoreNew = exitChooser.scoreOf(myFlow, cell, chosen);
                    if (!Double.isNaN(scoreOld) && !Double.isNaN(scoreNew)
                            && scoreOld - scoreNew >= commitRelease) {
                        release = true;
                    } else if (Double.isNaN(scoreOld) || Double.isNaN(scoreNew)) {
                        commitReleaseNaNs++;
                    }
                }
                if (release) {
                    commitReleases++;
                } else {
                    chosen = before;
                    commitHolds++;
                }
            }
            if (chosen >= 0) {
                if (authorityPref && chosen == pref) {
                    authorityOverrides++;
                }
                records.chosenExit[i] = (short) chosen;
                int d = myFlow.field(chosen).directionAt(cell);
                if (d >= 0) records.facing[i] = (byte) d;
            }
            if (stepsSinceChoose != null) {
                if (chosen == before) {
                    if (stepsSinceChoose[i] < Integer.MAX_VALUE) stepsSinceChoose[i]++;
                } else {
                    stepsSinceChoose[i] = 0;
                }
            }
            countReroute(i, before);
        }
    }

    /**
     * 出口偏好扩展点：默认无偏好（返回 -1），此时出口选择与历史行为逐位一致。
     *
     * <p>子类可覆盖以注入集体信息（如社会传播得到的已知出口）；偏好出口只有在评分不高于
     * 「最优评分 + {@link #preferenceMargin()}」时才被采纳，否则自动退回 F/S/C 最优，
     * 避免盲目从众把智能体引向更危险的出口。
     *
     * @param agent 智能体序号
     * @param cell  当前所在 cell 索引
     * @return 偏好出口序号；负值表示无偏好
     */
    protected int preferredExitFor(int agent, int cell) {
        return -1;
    }

    /** 偏好出口的容忍阈值（评分单位，0 表示只有不劣于最优才采纳）；默认 0。 */
    protected double preferenceMargin() {
        return 0.0;
    }

    /** 当前权威信任度（子类需要把"被指定的出口"当偏好注入时读它）。 */
    protected final double authorityStrength() {
        return authorityStrength;
    }

    /**
     * 候选出口掩码扩展点（部分可观测模型用）：bit i = 1 表示该 agent 可以"考虑"出口 i。
     *
     * <p>返回 {@code -1} 表示不限制（默认），此时出口选择与历史行为逐位一致——这是
     * 「不碰默认数值」的护栏，任何让默认模块逐步比较集合的改动都会破坏既有 digest。
     *
     * @param agent 智能体序号
     * @param cell  当前所在 cell 索引
     * @return 位掩码；{@code < 0} 表示全部出口都在候选集内
     */
    protected int candidateExitMask(int agent, int cell) {
        return -1;
    }

    /** §9 reroute_count：首次赋值不计，之后每次出口变化计 1 次。 */
    private void countReroute(int agent, short before) {
        if (before >= 0 && before != records.chosenExit[agent]) {
            records.rerouteCount[agent]++;
        }
    }

    /**
     * 子类扩展点：本步出口分配完成后调用（默认空实现）。
     *
     * <p>协同 / 引导类模块可在此基于 {@link #records()}、{@link #flowFields()} 与
     * {@link #gridView()} 覆写出口选择；default 模块不覆写，行为与 V1.0 完全一致
     * （不产生任何额外状态、不影响输出，因此 digest 不变）。
     */
    protected void afterExitAssignment(int step) {
        // 默认模块无协同行为
    }

    /** 子类可见的流场集（协同类模块做一致评分比较用）。 */
    protected FlowFieldSet flowFields() {
        return fieldSet;
    }

    /** 子类可见的拥堵场（per-agent 流场也要挂同一份拥堵代价，否则差异不纯粹）。 */
    protected CrowdField crowdView() {
        return crowd;
    }

    /** 子类可见的完整场景配置（per-agent 流场要按同一套权重重建）。 */
    protected ScenarioConfig configView() {
        return fullCfg;
    }

    /** 子类可见的网格。 */
    protected Grid2D gridView() {
        return grid;
    }

    /** 子类可见的出口评分器（协同类模块做「偏好 + 容忍阈值」重选）。 */
    protected ExitChooser chooser() {
        return exitChooser;
    }

    @Override
    public AgentOutput collectOutput() {
        AgentOutput out = new AgentOutput();
        if (records == null) return out;
        for (int i = 0; i < records.count; i++) {
            AgentOutput.AgentFrame f = new AgentOutput.AgentFrame();
            f.agentId = AgentRecords.agentId(i);
            int cell = records.cellIndex[i];
            f.cell = cell < 0 ? new int[]{0, 0} : new int[]{grid.ix(cell), grid.iy(cell)};
            f.state = records.state(i).name().toLowerCase();
            f.facing = records.facing[i] & 7;
            f.smokeExposure = records.smokeExposure[i];
            out.frames.add(f);
        }
        // FR-15：救援队进入轨迹（agentId = rescue-00xx），不计入疏散统计
        for (int t = 0; t < rescue.teamCount(); t++) {
            if (!rescue.isSpawned(t)) continue;
            int cell = rescue.cellOf(t);
            if (cell < 0) continue;
            AgentOutput.AgentFrame f = new AgentOutput.AgentFrame();
            f.agentId = RescueDirector.agentId(t);
            f.cell = new int[]{grid.ix(cell), grid.iy(cell)};
            f.state = rescue.hasArrived(t) ? "waiting" : "moving";
            f.facing = 0;
            f.smokeExposure = 0.0;
            out.frames.add(f);
        }
        return out;
    }

    @Override
    public void shutdown() {
        this.records = null;
        this.mover = null;
        this.fieldSet = null;
    }

    /** FR-15 AC-15-03：救援队首次到达时间（s）。 */
    @Override
    public double rescueArrivalTime() {
        return rescue == null ? -1.0 : rescue.firstArrivalTime();
    }

    /** §6.2.8 规则 1：终态集合判定（evacuated / incapacitated）。 */
    @Override
    public boolean allAgentsTerminal() {
        if (records == null || records.count == 0) {
            return true;
        }
        for (int i = 0; i < records.count; i++) {
            if (!records.state(i).isTerminal()) {
                return false;
            }
        }
        return true;
    }

    /** V1.1：出口通行约束是否实际生效（由 {@link MovementResolver} 是否注入模型决定）。 */
    @Override
    public boolean exitFlowActive() {
        return mover != null && mover.exitFlowActive();
    }

    /** §9 指标字典原始数据快照。 */
    @Override
    public AgentMetrics metrics() {
        if (records == null) {
            return null;
        }
        int n = records.count;
        String[] ids = new String[n];
        int[] cellIndex = new int[n];
        byte[] state = new byte[n];
        for (int i = 0; i < n; i++) {
            ids[i] = AgentRecords.agentId(i);
            cellIndex[i] = records.cellIndex[i];
            state[i] = records.state[i];
        }
        return new AgentMetrics(n, ids,
                records.evacuationStep.clone(), records.chosenExit.clone(), cellIndex,
                records.smokeExposure.clone(), records.waitingTotal.clone(),
                records.rerouteCount.clone(), state, allAgentsTerminal(),
                peakActiveByCell.clone());
    }

    /** §9 congestion_density：逐步更新每 cell 活动 Agent 数峰值（O(活动 Agent)）。 */
    private void updateCongestionPeak() {
        int touched = 0;
        for (int i = 0; i < records.count; i++) {
            if (!records.state(i).isActive()) {
                continue;
            }
            int c = records.cellIndex[i];
            if (c < 0) {
                continue;
            }
            if (stepCellCount[c] == 0) {
                touchedCells[touched++] = c;
            }
            stepCellCount[c]++;
        }
        for (int k = 0; k < touched; k++) {
            int c = touchedCells[k];
            if (stepCellCount[c] > peakActiveByCell[c]) {
                peakActiveByCell[c] = stepCellCount[c];
            }
            stepCellCount[c] = 0;
        }
    }

    public AgentRecords records() { return records; }

    /** 救援队视图（测试与设施插件用）。 */
    public RescueDirector rescue() { return rescue; }

    /** 设施插件可见的智能体视图：普通 Agent 在前，救援队在后（docs/spec/facility-plugin.md §2）。 */
    private final class AgentView implements AgentContext {
        @Override
        public int agentCount() {
            return records.count + rescue.teamCount();
        }

        @Override
        public int cellOf(int agent) {
            if (agent < records.count) {
                return records.cellIndex[agent];
            }
            int t = agent - records.count;
            return rescue.isSpawned(t) ? rescue.cellOf(t) : -1;
        }

        @Override
        public boolean isActive(int agent) {
            if (agent < records.count) {
                return records.state(agent).isActive();
            }
            int t = agent - records.count;
            return rescue.isSpawned(t) && !rescue.hasArrived(t);
        }

        @Override
        public double smokeExposureOf(int agent) {
            return agent < records.count ? records.smokeExposure[agent] : 0.0;
        }

        @Override
        public String agentIdOf(int agent) {
            return agent < records.count
                    ? AgentRecords.agentId(agent)
                    : RescueDirector.agentId(agent - records.count);
        }
    }

    private static int initialFacing(Grid2D grid, int cellIdx, java.util.List<ScenarioConfig.Exit> exits) {
        if (exits == null || exits.isEmpty()) return 0;
        int cx = grid.ix(cellIdx);
        int cy = grid.iy(cellIdx);
        int bestDx = 0, bestDy = -1, bestDist = Integer.MAX_VALUE;
        for (ScenarioConfig.Exit e : exits) {
            if (e == null || !e.enabled || e.cells == null) continue;
            for (int[] ec : e.cells) {
                if (ec == null || ec.length != 2) continue;
                int dx = ec[0] - cx;
                int dy = ec[1] - cy;
                int dist = Math.abs(dx) + Math.abs(dy);
                if (dist < bestDist) { bestDist = dist; bestDx = dx; bestDy = dy; }
            }
        }
        if (Math.abs(bestDx) >= Math.abs(bestDy)) return bestDx >= 0 ? 2 : 6;
        else return bestDy >= 0 ? 4 : 0;
    }
}

