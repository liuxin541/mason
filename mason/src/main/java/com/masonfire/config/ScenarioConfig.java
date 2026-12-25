package com.masonfire.config;

import com.fasterxml.jackson.annotation.JsonIgnore;

import java.util.ArrayList;
import java.util.List;

/**
 * PRD-PROD v2.6 §7.1 / docs/spec/scenario-config.schema.json 的 Java 绑定。
 *
 * <p>字段集合与冻结 Schema 的 75 个叶子字段一一对应；<b>不得新增字段</b>——
 * 根对象与多数子对象为 {@code additionalProperties: false}，新增字段会先被
 * Schema 校验拒绝（CFG-001）。M1 的 json-geometry-v1 最小样例采用「矩形网格内联」：
 * 几何由 {@code grid.nx/ny} + {@code exits[].cells} 表达，燃料由 FR-02 的
 * 内联默认 FuelMap 表达，均不引入新配置字段。
 *
 * <p>默认值采用字段初始化器；Jackson 只覆盖文件中显式出现的字段。
 * 缺省的顶层可选对象由 {@link #normalize()} 补齐，语义校验在
 * {@link ConfigLoader} 中完成。
 */
public class ScenarioConfig {

    public String scenarioId;
    public String schemaVersion;

    public Building building;
    public Grid grid;
    public List<FireSource> fireSources = new ArrayList<FireSource>();
    public Fire fire;
    public Smoke smoke;
    public Agents agents;
    public List<Exit> exits = new ArrayList<Exit>();
    public List<Facility> facilities = new ArrayList<Facility>();
    public Rescue rescue;
    public Simulation simulation;
    public Pathing pathing;
    public Behavior behavior;
    public Outputs outputs;
    public Visualization visualization;

    // ===== 运行期派生值：不属于 §7.1 契约字段，不参与 Schema 校验 =====
    /** FR-06 规则 4：规范化配置的 SHA-256，写入 manifest.configHash。 */
    @JsonIgnore
    public String configHash;
    /** FR-01 规则 3：输入几何哈希；BIM 分支为文件字节 SHA-256，内联分支为规范化配置串哈希。 */
    @JsonIgnore
    public String inputHash;
    /** 配置文件名（日志脱敏后仅保留最后两级）。 */
    @JsonIgnore
    public String sourceName;
    /** 阶段 B：ifc-subset-v1 解析后的 BIM 几何（运行期缓存，避免重复解析 6.4MB 样例）。 */
    @JsonIgnore
    public com.masonfire.bim.BuildingGeometry geometry;
    /** 阶段 B：ifc-subset-v1 目标楼层 2D 提取结果（运行期缓存）。 */
    @JsonIgnore
    public com.masonfire.bim.PlanExtractor.Result bimPlan;
    /** 阶段 B：解析出的 BIM 文件绝对路径（日志只输出末级目录 + 文件名）。 */
    @JsonIgnore
    public java.nio.file.Path bimFile;
    /** V3-8：json-geometry-v1 + Blender 模型几何 sidecar（blender-plan-v1）。 */
    @JsonIgnore
    public com.masonfire.bim.BlenderPlan geometryPlan;

    /** 补齐缺省的顶层对象；不改写用户显式给出的值。 */
    public void normalize() {
        if (building == null) {
            throw new IllegalStateException("building is required (schema catches this: CFG-001)");
        }
        if (grid == null) {
            grid = new Grid();
        }
        if (fire == null) {
            fire = new Fire();
        }
        if (smoke == null) {
            smoke = new Smoke();
        }
        if (simulation == null) {
            simulation = new Simulation();
        }
        if (pathing == null) {
            pathing = new Pathing();
        }
        if (behavior == null) {
            behavior = new Behavior();
        }
        if (outputs == null) {
            outputs = new Outputs();
        }
        if (rescue == null) {
            rescue = new Rescue();
        }
        if (agents == null) {
            agents = new Agents();
        }
        if (visualization == null) {
            visualization = new Visualization();
        }
    }

    public static class Building {
        public String bimFormat;
        public double[] origin;
        public int[] gridMax = {500, 500};
        /** bimFormat=ifc-subset-v1 时必填；相对路径，禁止 '..' 与绝对路径（SEC-001）。 */
        public String bimPath;
        /** 目标楼层名称或 0-based 序号；Jackson 对 string/int 都绑定为 Object。 */
        public Object storey;
    }

    public static class Grid {
        public Integer nx;
        public Integer ny;
        public double cellSizeM = 0.5;
    }

    public static class FireSource {
        public double startTime = 0.0;
        public double heatReleaseRate;
        public int[] cell;
    }

    public static class Fire {
        /** 火焰构件 id（构件化 V1.1）；空 = 默认 {@code simplified-fire-v1}。 */
        public String modelId;
        /** 构件版本约束；空 = 不校验。 */
        public String modelVersion;
        public double fireBlockThreshold = 0.5;
        public double spreadRate = 0.0;
    }

    public static class Smoke {
        /** 烟气构件 id（构件化 V1.1）：{@code simplified-v1} / {@code none}。 */
        public String model = "simplified-v1";
        /** 构件版本约束；空 = 不校验。 */
        public String modelVersion;
        public double diffusionCoeff = 0.2;
        public double decayRate = 0.001;
        public double smokeYield = 0.1;
        public double maxConcentration = 1000000.0;
    }

    public static class Agents {
        public int count = 0;
        public int seed = 0;
        public String moduleId;
        public String moduleVersion;
        public String spawnMode = "random";
        public List<int[]> spawnCells;
        public Integer spawnSeed;
    }

    public static class Exit {
        public String exitId;
        public double width;
        public boolean enabled = true;
        public List<int[]> cells;
    }

    /**
     * §7.1 facilities[]（FR-13/14/16）。
     *
     * <p>{@code magnitude}/{@code magnitudeUnit}/{@code range} 描述 FacilityEffect（facility-plugin.md §4）；
     * {@code activationTime} 为设施生效时刻（FR-16「到达时间」）；{@code breachSeconds} 为窗户破拆耗时
     * （FR-14 AC-14-02）。缺省时按类型取默认：hydrant=extinguish/kW、window=escape/m、
     * rescue=guide/person_per_s，magnitude 缺省取 capacity。
     */
    public static class Facility {
        public String type;
        public String facilityId;
        public int[] cell;
        public boolean enabled = true;
        public double capacity;
        public Double magnitude;
        public String magnitudeUnit;
        public double range = 1.0;
        public double activationTime = 0.0;
        public double breachSeconds = 0.0;
    }

    public static class Rescue {
        public int maxTeams = 0;
        public double startTime = 0.0;
        public int[] entryCell;
        public int searchRadius = 10;
        public int searchIntervalSteps = 10;
        public int guideDurationSteps = 100;
        public int spawnTimeoutSteps = 100;
    }

    public static class Simulation {
        public int maxSteps = 7200;
        public double maxTime = 1200.0;
        public double timeStep = 0.1;
        public int maxExits = 20;
        public int flowfieldMemoryBudgetMB = 100;
        public int agentMemoryBudgetMB = 50;
    }

    public static class Pathing {
        public int recomputeInterval = 50;
        public double flowCostWeight = 1.0;
        public double smokeExposureWeight = 1.0;
        public double smokePenaltyWeight = 2.0;
        public double crowdWeight = 1.0;
        public double exitCostEpsilon = 1e-6;
        public int emergencyRecomputeThreshold = 5;
    }

    public static class Behavior {
        public double smokeAvoidThreshold = 500.0;
        public double smokeBlockThreshold = 2000.0;
        public int rerouteCooldown = 20;
        public double herdingWeight = 0.3;
        public int herdingRadius = 3;
        public int herdingMinNeighbors = 3;
        public int cellCapacity = 2;
        public double baseSpeed = 1.2;
        public double smokeSpeedPenalty = 0.05;
        public int stuckTimeout = 100;
        public double incapacitationSmokeDose = 30000.0;
        public int maxCellsPerStep = 2;
        public String speedRounding = "half-even";
        public boolean removeIncapacitated = false;
        public boolean lateralAvoidEnabled = true;
        public boolean waitingResetOnRecompute = true;
        public String lateralPriority = "left-front-right-front-left-right-left-back-right-back-back";
    }

    public static class Outputs {
        public List<String> metrics = new ArrayList<String>();
        public double trajectoryInterval = 1.0;
        public double exitFlowWindowSeconds = 10.0;
        public double logInfoSampleRate = 1.0;
    }

    /**
     * §7.1 visualization[]（FR-20 可视化性能自适应）。
     *
     * <p>缺省关闭；关闭时不分配渲染资源，核心仿真照常（FR-05 规则 3）。
     * 开启时按 {@code quality} 决定基础像素尺度（high=4 / medium=2 / low=1），
     * 乘以 {@code pixelRatio} 得到有效尺度；{@code autoDowngrade} 在大网格时自动降档，
     * 降档仅影响渲染分辨率，不改变任何仿真状态或指标。
     */
    public static class Visualization {
        public boolean enabled = false;
        public String quality = "high";
        public double pixelRatio = 1.0;
        public boolean autoDowngrade = true;
        public int highMaxCells = 22500;
        public int mediumMaxCells = 90000;
    }
}
