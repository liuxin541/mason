package com.masonfire.core;

import com.masonfire.spi.FireBlockChange;

import com.masonfire.agent.AgentModule;
import com.masonfire.agent.AgentModuleConfig;
import com.masonfire.agent.AgentModuleRegistry;
import com.masonfire.bim.BuildingGeometry;
import com.masonfire.config.ConfigException;
import com.masonfire.config.ConfigHasher;
import com.masonfire.config.ScenarioConfig;
import com.masonfire.fire.ComponentWiring;
import com.masonfire.fire.FireModel;
import com.masonfire.fire.SmokeModel;
import com.masonfire.grid.Grid2D;
import com.masonfire.output.FrameRenderer;
import com.masonfire.output.JsonlLogger;
import com.masonfire.output.RunManifest;
import com.masonfire.output.RunWriter;
import com.masonfire.output.TrajectoryWriter;
import com.masonfire.reproduce.SeedDeriver;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** §7.3 {@code SimContext}：持有环境场、配置、输出通道与运行期状态。 */
public final class SimContext implements AutoCloseable {

    public final ScenarioConfig config;
    public final Grid2D grid;
    public final FireModel fire;
    public final SmokeModel smoke;
    public final FrameRenderer renderer;
    public final RunManifest manifest;
    public final JsonlLogger logger;
    public final TrajectoryWriter trajectory;
    public final RunWriter runWriter;
    public final Path runDir;
    public final int spawnSeed;
    public final double dt;
    public final AgentModule agentModule;
    /** 阶段 B / B4：BIM 3D 几何表（仅可视化消费）；非 BIM 场景为 null。 */
    public final BuildingGeometry geometry;
    /** 步数预算体检（只读）：按几何与基础速度推出的参考步数，供面板/日志对照 maxSteps。 */
    public final int stepBudgetEstimate;

    public int step;
    public double time;
    public boolean terminated;

    /**
     * 设施插件可见的智能体视图（docs/spec/facility-plugin.md §2）。由智能体模块在 init 期注册；
     * 无模块时保持 {@link com.masonfire.facility.AgentContext#EMPTY}。
     */
    public com.masonfire.facility.AgentContext agentView = com.masonfire.facility.AgentContext.EMPTY;

    /**
     * 设施效果产生的火焰阻断变化（FR-13 AC-13-04）。内核实现在第 7 步统一排空并写
     * {@code fire_block_changed} 事件、在第 8 步据此触发 L1 重算。
     */
    public final java.util.List<com.masonfire.spi.FireBlockChange> pendingFireBlockChanges =
            new java.util.ArrayList<com.masonfire.spi.FireBlockChange>();

    /** FR-14 AC-14-07：初始启用出口数（动态出口变更前的基线）。 */
    public int exitCountInitial;

    /**
     * 出口集合版本号：每次动态新增/关闭出口 +1（FR-14）。智能体模块比对自身已消费版本，
     * 发现变化即重算本地流场并刷新出口相关派生量（per-cell 容量等）。
     */
    public int exitSetVersion;

    // ============================================================
    // 指挥广播（仿真期人工干预，V1.2 实验特性）
    // ============================================================

    /**
     * 指挥员当前广播的出口序号（-1 = 无指引）。
     *
     * <p>语义是「指挥员宣布：请前往这个出口」——一条高权威度的信息，不是强制改道。
     * 是否真的切换由各模块自己的信任规则决定：{@code coordinated} 采纳并受 {@code trustMargin}
     * 约束，{@code default} 完全不读（保证不开广播时数值逐位不变）。
     */
    public volatile int guidanceExit = -1;

    /**
     * 分流指令的第二个出口（-1 = 不分流，全体走 {@link #guidanceExit}）。
     *
     * <p>语义是「分头走」而不是「一起走」：真实指挥几乎不会让所有人挤同一个门，
     * 而是按区/按人分流。单出口指令在几何上有一个致命弱点——它只能改「终点」，
     * 改不了「前 80% 共用主干道」这件事；分流能同时改终点和终点上的负载。
     */
    public volatile int guidanceExit2 = -1;

    /**
     * 分流比例（0..1）：按 agent 序号确定性散列分配，0.5 = 一半去 {@link #guidanceExit}、
     * 一半去 {@link #guidanceExit2}。
     *
     * <p>用序号散列而不是「前 N 个」，是因为 {@code spawnMode=explicit} 时序号与 y 坐标同序，
     * 取前 N 个等于「只通知北边一半人」，会把「分流」和「只通知一部分人」两件事搅在一起。
     */
    public volatile double guidanceQuota = 1.0;

    /** 广播下发时的步号（-1 = 无指引），用于报告与前端回显。 */
    public volatile int guidanceStep = -1;

    /**
     * 广播版本号：每次下发/清除 +1。模块据此判断「新指令」而非每步重复处理，
     * 也便于以后做多条指令排队。
     */
    public volatile int guidanceVersion = 0;

    /**
     * 运行期人工封堵出口的待处理标记：控制器把某个出口的所有 cell 置为不可通行后置 true，
     * 内核在下一帧第 3 步统一收口——{@link #exitSetVersion} +1、标记 L1 重算、写 {@code agent_reroute}。
     *
     * <p>为什么不在控制器里直接改版本号：出口集合变化必须走内核同一处收口，
     * 否则「设施关窗」与「人工封堵」两条路径的副作用会不一致。
     */
    public volatile boolean pendingExitChange;

    /**
     * 指挥下发的「就地停令」步数（0 = 无停令）。
     *
     * <p>与 {@code mason.behavior.holdSteps} 的区别是**谁做的决定**：后者是每个智能体
     * 看到前方一格烟超阈值后自主选择等待，有触发条件、有上限、不需要外部输入；
     * 停令是外部一次性下发的，没有烟条件——指挥说停就停，停满这么多步自动解除。
     *
     * <p>这条参数存在的意义是把「停」和「判断」拆开：如果自主等待亏，是因为
     * 「停」这个动作本身亏，还是因为「谁来定该不该停」的能力不足？
     * 停令给出的答案与自主等待一致时，说明问题在动作；不一致时，说明问题在判断。
     */
    public volatile int orderHoldSteps = 0;

    /**
     * 停令的作用范围：0 = 全员，1 = 奇数序号，2 = 偶数序号，3 = 浓的一半，4 = 淡的一半。
     *
     * <p>只停一半人不是「削弱指令」，是**用指令制造错峰**：全员同停只会整体后移，
     * 而分波次停能让先走的那一半拉开间距，效果应当接近 §49 里那点自然拥挤
     * （{@code crowdSlowdown=0.03} 的 −20.1%）——如果成立，「错峰」就是可以指挥的。
     *
     * <p>3/4 两档按「在场者所在格浓度的中位数」切分，而不是绝对阈值：
     * 各场景的人均浓度只有 100~300，固定阈值 500 会让「烟里根本没人」。
     *
     * <p>5/6 两档换成「通行状态」：5 = 前方一格已满（正在排队），6 = 前方未满（正在通行）。
     * 它们把"计量放行"做成一条命令：停 6 等于给闸门限流、让队列排空；
     * 停 5 等于让走不动的人先在原地等着。
     */
    public volatile int orderHoldScope = 0;

    /**
     * 停令的周期长度（0 = 一次性停令，沿用 §50 语义）。
     *
     * <p>非零时停令变成**占空比**：每 {@code period} 步里停 {@code steps} 步、其余照走，
     * 循环到仿真结束。这是对 §50/§51 那个死结的直接验证——停令只会变坏是不是因为
     * 它**常驻**？把它改成周期性，等价于把"错峰"从物理现象变成可下发的指令。
     */
    public volatile int orderHoldPeriod = 0;

    /**
     * 占空比停令的相位：0 = 全员同相（一起走走停停），1 = 按序号错开（各停各的节拍）。
     *
     * <p>这两档是"节拍"这个维度上的两个极端：同相是**整体脉冲式暂停**，
     * 错相才是真正的**错峰**。若错相能复制 §49 那种物理错峰的收益，
     * 就说明"错峰"不是物理现象的特权，而是可以指挥的排班。
     */
    public volatile int orderHoldStagger = 0;

    /** 停令下发时的步号（-1 = 无停令），用于报告与前端回显。 */
    public volatile int orderHoldStep = -1;

    /** 停令版本号：每次下发/清除 +1，模块据此判断「新指令」。 */
    public volatile int orderHoldVersion = 0;

    /**
     * 智能体模块的运行期选项（构件切换时由 {@code /components} 传入，形如
     * {@code mason.perception.smokeAware=false}）。
     *
     * <p>优先级：这里 &gt; 系统属性 {@code -D} &gt; 模块默认值。放这里而不是直接改
     * {@code System.setProperty}，是为了让"这个 run 用了什么参数"能被 manifest/日志追溯，
     * 也不会一次勾选把同 JVM 里别的 run 悄悄改掉。
     */
    public final java.util.Map<String, String> agentOptions = new java.util.LinkedHashMap<String, String>();


    public SimContext(ScenarioConfig cfg, Path outRoot, String runTag) throws Exception {
        this(cfg, outRoot, runTag, Paths.get("logs"), java.util.Collections.<String, String>emptyMap());
    }

    /** 可指定日志目录（测试用临时目录；默认按 §7.6 写 logs/）。 */
    public SimContext(ScenarioConfig cfg, Path outRoot, String runTag, Path logDir) throws Exception {
        this(cfg, outRoot, runTag, logDir, java.util.Collections.<String, String>emptyMap());
    }

    /** 全参构造：可带智能体模块选项（构件切换 / 插件勾选走这条）。 */
    public SimContext(ScenarioConfig cfg, Path outRoot, String runTag, Path logDir,
                      java.util.Map<String, String> agentOpts) throws Exception {
        this.config = cfg;
        this.dt = cfg.simulation.timeStep;
        if (agentOpts != null && !agentOpts.isEmpty()) {
            this.agentOptions.putAll(agentOpts);
        }

        // V0.2 FR-07：加载智能体模块（缺省 mock）。失败（MOD-001/002）向上抛出，由调用方记录。
        this.agentModule = AgentModuleRegistry.load(
                cfg.agents == null ? null : cfg.agents.moduleId,
                cfg.agents == null ? null : cfg.agents.moduleVersion);

        // FR-01：BIM 分支用 PlanExtractor 推导的 2D 网格；json-geometry-v1 保留内联矩形路径。
        final boolean bim = "ifc-subset-v1".equals(cfg.building.bimFormat) && cfg.bimPlan != null;
        if (bim) {
            this.grid = cfg.bimPlan.grid;
            this.geometry = cfg.bimPlan.geometry;
        } else {
            this.grid = Grid2D.rectangle(cfg.grid.nx, cfg.grid.ny);
            this.geometry = cfg.geometry;
        }
        for (ScenarioConfig.Exit e : cfg.exits) {
            if (e.enabled && e.cells != null && !e.cells.isEmpty()) {
                grid.markExitCells(e.exitId, e.cells);
            }
        }
        String badExit = grid.firstInvalidExit();
        if (badExit != null) {
            throw new com.masonfire.config.ConfigException("CFG-013", "$.exits[].cells",
                    "exit " + badExit + " has no adjacent passable cell");
        }
        this.exitCountInitial = com.masonfire.facility.WindowPlugin.countActiveExits(grid);
        this.stepBudgetEstimate = StepBudget.estimate(cfg, grid);

        this.fire = com.masonfire.fire.FireModelRegistry.load(grid, cfg);
        if (bim) {
            // 显式对齐 FR-02 燃料覆盖：可燃 cell 集合之外清零（V1.0 口径 = 全部静态可通行 cell）。
            java.util.Set<Integer> fuel = new java.util.HashSet<Integer>();
            for (int idx : cfg.bimPlan.fuelCellIndices) {
                fuel.add(idx);
            }
            for (int i = 0; i < grid.size(); i++) {
                if (!fuel.contains(i)) {
                    fire.setFuelLoad(grid.ix(i), grid.iy(i), 0.0f);
                }
            }
        }
        this.smoke = com.masonfire.fire.SmokeModelRegistry.load(grid, cfg, fire);
        // 构件化 V1.1：依赖闭包校验（MOD-003）。缺失即启动失败，避免静默产出错误结果。
        ComponentWiring.validate(cfg, fire, smoke);
        this.renderer = new FrameRenderer(grid, vizConfig(cfg));
        this.spawnSeed = SeedDeriver.spawnSeed(cfg.agents.seed, cfg.agents.spawnSeed);

        String tag = (runTag == null || runTag.length() == 0) ? "" : "-" + runTag;
        String id = cfg.scenarioId + "-" + cfg.configHash.substring(0, 8) + tag;
        this.runDir = outRoot.resolve(id);
        this.manifest = buildManifest(cfg, id);
        writeAgentOptions();
        this.logger = new JsonlLogger(logDir, id, cfg.outputs.logInfoSampleRate);
        this.trajectory = new TrajectoryWriter(runDir, id);
        this.runWriter = new RunWriter(runDir, id);
    }

    /**
     * 把本 run 实际生效的模块选项写进 run 目录的 {@code agent-options.json}。
     *
     * <p>为什么不写 manifest：{@code output-spec.schema.json} 的 runManifest 是
     * {@code additionalProperties=false} 的冻结对象，新增字段必须升 spec + 同步 PRD。
     * 实验记录需要"这组到底用了什么参数"时，读这个旁挂文件即可；参数对 configHash 的影响
     * 由控制器的 components 签名负责（见 {@code SimHttpServer.controller.componentSignature}）。
     */
    private void writeAgentOptions() {
        if (agentOptions == null || agentOptions.isEmpty()) {
            return;
        }
        try {
            java.nio.file.Files.createDirectories(runDir);
            com.fasterxml.jackson.databind.ObjectMapper mapper =
                    new com.fasterxml.jackson.databind.ObjectMapper();
            mapper.enable(com.fasterxml.jackson.databind.SerializationFeature.INDENT_OUTPUT);
            mapper.writeValue(runDir.resolve("agent-options.json").toFile(), agentOptions);
        } catch (Exception e) {
            // 旁挂文件写失败不影响仿真；日志里留痕即可
            System.err.println("agent-options.json write failed: " + e.getMessage());
        }
    }

    /**
     * 记录一次运行中热改参数（不重建）：追加到 run 目录的 {@code agent-options-hot.jsonl}。
     *
     * <p>为什么不改 {@code agent-options.json}：那是"启动时生效的配置"，manifest 与
     * configHash 都指向它。热改是叠加在运行期的一层覆盖，必须能和启动配置分开看，
     * 否则事后无法判断"这组数据用的到底是哪一版参数"。
     *
     * @param key    参数键
     * @param before 改前值（null 表示用默认）
     * @param after  改后值
     * @param step   生效步号
     */
    public void recordHotOption(String key, String before, String after, int step) {
        try {
            java.nio.file.Files.createDirectories(runDir);
            StringBuilder sb = new StringBuilder(160);
            sb.append("{\"step\":").append(step)
                    .append(",\"key\":\"").append(escapeJson(key)).append('"')
                    .append(",\"before\":").append(before == null ? "null" : "\"" + escapeJson(before) + "\"")
                    .append(",\"after\":\"").append(escapeJson(after)).append("\"}\n");
            java.nio.file.Files.write(runDir.resolve("agent-options-hot.jsonl"),
                    sb.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8),
                    java.nio.file.StandardOpenOption.CREATE,
                    java.nio.file.StandardOpenOption.APPEND);
        } catch (Exception e) {
            System.err.println("agent-options-hot.jsonl write failed: " + e.getMessage());
        }
    }

    private static String escapeJson(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private RunManifest buildManifest(ScenarioConfig cfg, String id) {
        RunManifest m = new RunManifest();
        m.manifestId = id;
        m.projectVersion = "0.3.0";
        m.gitCommit = gitCommit();
        m.masonVersion = "20";
        m.javaVersion = System.getProperty("java.version", "unknown");
        m.jvmArgs = sortedJvmArgs();
        m.os = System.getProperty("os.name", "unknown") + " "
                + System.getProperty("os.version", "") + " "
                + System.getProperty("os.arch", "");
        m.depsHash = depsHash();
        m.spatialModel = "grid2d";
        m.scheduler = "deterministic-fixed-step";
        m.configHash = cfg.configHash;
        m.inputHash = cfg.inputHash;
        m.seed = cfg.agents.seed;
        m.spawnMode = cfg.agents.spawnMode;
        m.spawnSeed = spawnSeed;
        m.epsMetric = 0.001;
        m.agentModuleId = agentModule.id();
        m.agentModuleVersion = agentModule.version();
        m.simulationStatus = "complete";
        m.terminationReason = "max_steps";
        m.startTime = OffsetDateTime.now().format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
        m.exitCode = 0;
        return m;
    }

    /** git rev-parse HEAD；无 git 环境用 7 位 0 占位（满足 ^[0-9a-f]{7,40}$）。 */
    private static String gitCommit() {
        try {
            Process p = new ProcessBuilder("git", "rev-parse", "HEAD")
                    .redirectErrorStream(true).start();
            BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8));
            String line = r.readLine();
            p.waitFor();
            if (line != null && line.matches("[0-9a-f]{7,40}")) {
                return line.trim();
            }
        } catch (Exception ignored) {
            // 离线/无 git 环境
        }
        return "0000000";
    }

    /** FR-20：把配置中的 visualization 段映射为渲染配置；未启用时回退默认（high），保持既有渲染行为。 */
    private static FrameRenderer.RenderConfig vizConfig(ScenarioConfig cfg) {
        ScenarioConfig.Visualization v = cfg.visualization;
        if (v == null || !v.enabled) {
            return FrameRenderer.RenderConfig.DEFAULT;
        }
        return new FrameRenderer.RenderConfig(
                v.quality, v.pixelRatio, v.enabled, v.autoDowngrade, v.highMaxCells, v.mediumMaxCells);
    }

    private static List<String> sortedJvmArgs() {        List<String> args = new ArrayList<String>(ManagementFactory.getRuntimeMXBean().getInputArguments());
        Collections.sort(args);
        return args;
    }

    /** D-7 未决项的实现选择：运行时 classpath 上 jar 文件名排序后的 SHA-256。 */
    private static String depsHash() {
        String cp = System.getProperty("java.class.path", "");
        List<String> names = new ArrayList<String>();
        for (String part : cp.split(java.io.File.pathSeparator)) {
            if (part.toLowerCase().endsWith(".jar")) {
                names.add(new java.io.File(part).getName());
            }
        }
        Collections.sort(names);
        StringBuilder sb = new StringBuilder();
        for (String n : names) {
            sb.append(n).append('\n');
        }
        return ConfigHasher.sha256(sb.toString());
    }

    @Override
    public void close() throws Exception {
        trajectory.close();
        logger.close();
    }
}
