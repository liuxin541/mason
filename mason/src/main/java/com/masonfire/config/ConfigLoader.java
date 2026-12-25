package com.masonfire.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.masonfire.bim.BimException;
import com.masonfire.bim.GeometryImporter;
import com.masonfire.bim.PlanExtractor;
import com.networknt.schema.JsonSchema;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SpecVersion;
import com.networknt.schema.ValidationMessage;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * FR-06 / PRD-PROD v2.6 §6.1 场景配置加载。
 *
 * <p>顺序固定：文件可读（CFG-002）→ 解析 JSON → 必填字段路径检查（CFG-001）
 * → networknt draft-07 Schema 校验（CFG-001，带字段路径）→ schemaVersion
 * 主版本兼容（CFG-003）→ Jackson 绑定 → 跨字段语义校验（CFG-008/CFG-011）。
 *
 * <p>Schema 只从 classpath {@code /spec/scenario-config.schema.json} 读取；
 * 该文件由 pom 把 {@code docs/spec/} 作为资源打包，冻结 spec 保持单一来源。
 */
public final class ConfigLoader {

    public static final String SCHEMA_RESOURCE = "/spec/scenario-config.schema.json";
    public static final int SUPPORTED_MAJOR = 1;
    public static final int SUPPORTED_MINOR = 0;

    /**
     * §7.5：阈值/权重/容量/数量/gridMax 等参数越界属 CFG-008，
     * 而 Schema/枚举/未知字段属 CFG-001。Schema 只报字段路径，这里按字段名分流。
     */
    private static final Set<String> PARAMETER_FIELDS = new HashSet<String>(Arrays.asList(
            "gridMax", "nx", "ny", "cellSizeM", "spreadRate", "fireBlockThreshold",
            "diffusionCoeff", "decayRate", "smokeYield", "maxConcentration",
            "maxSteps", "maxTime", "timeStep", "maxExits",
            "flowfieldMemoryBudgetMB", "agentMemoryBudgetMB", "count", "width",
            "cellCapacity", "herdingWeight", "smokeAvoidThreshold", "smokeBlockThreshold",
            "trajectoryInterval", "exitFlowWindowSeconds", "logInfoSampleRate",
            // FR-13/14/16 设施参数
            "capacity", "magnitude", "range", "activationTime", "breachSeconds",
            // FR-15 救援队参数
            "maxTeams", "startTime", "searchRadius", "searchIntervalSteps",
            "guideDurationSteps", "spawnTimeoutSteps",
            // 行为/寻路数值参数（越界同属 §7.5 CFG-008）
            "maxCellsPerStep", "rerouteCooldown", "herdingRadius", "herdingMinNeighbors",
            "baseSpeed", "smokeSpeedPenalty", "stuckTimeout", "incapacitationSmokeDose",
            "recomputeInterval", "flowCostWeight", "smokeExposureWeight",
            "smokePenaltyWeight", "crowdWeight", "exitCostEpsilon",
            "emergencyRecomputeThreshold"));

    private final ObjectMapper mapper = new ObjectMapper();
    private final JsonSchema jsonSchema;
    private final JsonNode schemaNode;
    private final List<String> warnings = new ArrayList<String>();

    public ConfigLoader() throws ConfigException {
        this(null);
    }

    /** @param schemaPath 覆盖 classpath 中的 Schema（用于独立复核 / 外部对账） */
    public ConfigLoader(Path schemaPath) throws ConfigException {
        try {
            byte[] bytes;
            if (schemaPath != null) {
                bytes = Files.readAllBytes(schemaPath);
            } else {
                InputStream in = ConfigLoader.class.getResourceAsStream(SCHEMA_RESOURCE);
                if (in == null) {
                    throw new ConfigException("CFG-002", SCHEMA_RESOURCE, "schema resource missing on classpath");
                }
                bytes = readAll(in);
            }
            this.schemaNode = mapper.readTree(bytes);
            this.jsonSchema = JsonSchemaFactory
                    .getInstance(SpecVersion.VersionFlag.V7)
                    .getSchema(new String(bytes, StandardCharsets.UTF_8));
        } catch (ConfigException e) {
            throw e;
        } catch (IOException e) {
            throw new ConfigException("CFG-002", SCHEMA_RESOURCE, "schema unreadable: " + e.getMessage());
        }
    }

    public List<String> warnings() {
        return warnings;
    }

    /** 加载文件并返回已填充默认值、已通过全部校验的配置。 */
    public ScenarioConfig load(Path configPath) throws ConfigException {
        if (configPath == null || !Files.isRegularFile(configPath) || !Files.isReadable(configPath)) {
            throw new ConfigException("CFG-002", "$.config", "config file not found or unreadable: " + configPath);
        }
        final byte[] bytes;
        try {
            bytes = Files.readAllBytes(configPath);
        } catch (IOException e) {
            throw new ConfigException("CFG-002", "$.config", "config file unreadable: " + e.getMessage());
        }
        return load(bytes, configPath.toString(), configPath.toAbsolutePath().getParent());
    }

    /** 供测试与嵌入式调用：直接传 JSON 字节（baseDir 为空时按当前工作目录解析 BIM 路径）。 */
    public ScenarioConfig load(byte[] bytes, String sourceName) throws ConfigException {
        return load(bytes, sourceName, null);
    }

    /** 带 BIM 路径基准目录的加载入口（测试 / 嵌入式调用；baseDir 为空时回退当前工作目录）。 */
    public ScenarioConfig load(byte[] bytes, String sourceName, Path baseDir) throws ConfigException {
        final JsonNode root;
        try {
            root = mapper.readTree(bytes);
        } catch (IOException e) {
            throw new ConfigException("CFG-001", "$", "malformed JSON: " + e.getMessage());
        }
        if (root == null || !root.isObject()) {
            throw new ConfigException("CFG-001", "$", "root must be a JSON object");
        }

        // 1) 必填字段路径检查：保证 AC-06-02 的错误信息一定带 $.path
        List<String> missing = new ArrayList<String>();
        collectMissing(schemaNode, root, "$", missing);
        if (!missing.isEmpty()) {
            throw new ConfigException("CFG-001", missing.get(0),
                    "missing required field(s): " + join(missing));
        }

        // 2) draft-07 Schema 校验（additionalProperties / enum / 数值边界）
        Set<ValidationMessage> errors = jsonSchema.validate(root);
        if (errors != null && !errors.isEmpty()) {
            StringBuilder sb = new StringBuilder("schema validation failed: ");
            boolean parameterOnly = true;
            int i = 0;
            for (ValidationMessage m : errors) {
                if (i++ > 0) {
                    sb.append("; ");
                }
                sb.append(m.getMessage());
                if (!isParameterViolation(m.getMessage())) {
                    parameterOnly = false;
                }
            }
            throw new ConfigException(parameterOnly ? "CFG-008" : "CFG-001", "$", sb.toString());
        }

        // 3) schemaVersion 主/次/补丁版本策略（FR-06 规则 2）
        checkSchemaVersion(root.path("schemaVersion").asText());

        // 4) Jackson 绑定（FAIL_ON_UNKNOWN_PROPERTIES 默认开启，双保险）
        final ScenarioConfig cfg;
        try {
            cfg = mapper.treeToValue(root, ScenarioConfig.class);
        } catch (Exception e) {
            throw new ConfigException("CFG-001", "$", "config binding failed: " + e.getMessage());
        }
        cfg.normalize();
        cfg.configHash = ConfigHasher.hashNode(root);
        cfg.sourceName = sourceName;

        if ("ifc-subset-v1".equals(cfg.building.bimFormat)) {
            loadBimBranch(cfg, baseDir);
        } else if (cfg.building.bimPath != null && !cfg.building.bimPath.trim().isEmpty()) {
            // V3-8：json-geometry-v1 可选几何 sidecar（blender-plan-v1），让 Blender 模型驱动 2D 网格
            loadBlenderPlanBranch(cfg, baseDir);
        } else {
            cfg.inputHash = ConfigHasher.sha256(ConfigHasher.canonicalize(root) + "|geometry-v1-inline");
        }

        // 5) 跨字段语义校验（Schema 表达不了的部分）
        validateSemantics(cfg);
        return cfg;
    }

    /**
     * 阶段 B / B3：ifc-subset-v1 分支。
     *
     * <p>顺序：必填 bimPath（CFG-001）→ 路径解析（SEC-001）→ 文件字节 SHA-256（AC-01-04）
     * → 语义映射（BIM-001/002）→ 目标楼层 2D 提取（BIM-003）→ 推导网格尺寸回写
     * → 导出出口候选并入 cfg.exits（配置显式项优先）。
     * 推导出的 nx/ny 会让后续既有的 cell 越界校验照常生效。
     */
    private void loadBimBranch(ScenarioConfig cfg, Path baseDir) throws ConfigException {
        String raw = cfg.building.bimPath;
        if (raw == null || raw.trim().isEmpty()) {
            throw new ConfigException("CFG-001", "$.building.bimPath",
                    "bimPath is required when bimFormat=ifc-subset-v1");
        }
        Path file = resolveBimPath(raw.trim(), baseDir);
        cfg.bimFile = file;
        try {
            byte[] bytes = Files.readAllBytes(file);
            cfg.inputHash = GeometryImporter.sha256(bytes);
            cfg.geometry = GeometryImporter.importIfc(file);
        } catch (BimException e) {
            throw new ConfigException(e.code(), "$.building.bimPath",
                    mask(file) + ": " + e.getMessage());
        } catch (IOException e) {
            throw new ConfigException("CFG-002", "$.building.bimPath",
                    "BIM file unreadable: " + mask(file) + ": " + e.getMessage());
        }

        String storeySel = cfg.building.storey == null ? null : String.valueOf(cfg.building.storey);
        if (cfg.geometry.storey(storeySel) == null) {
            throw new ConfigException("CFG-001", "$.building.storey",
                    "unknown storey '" + storeySel + "'; available: " + cfg.geometry.storeys());
        }
        int[] gm = cfg.building.gridMax == null ? new int[]{500, 500} : cfg.building.gridMax;
        double ox = cfg.building.origin == null || cfg.building.origin.length < 2
                ? 0.0 : cfg.building.origin[0];
        double oy = cfg.building.origin == null || cfg.building.origin.length < 2
                ? 0.0 : cfg.building.origin[1];
        PlanExtractor.Options opt = new PlanExtractor.Options(
                storeySel, cfg.grid.cellSizeM, gm[0], gm[1], ox, oy,
                cfg.simulation.maxExits);
        try {
            cfg.bimPlan = PlanExtractor.extract(cfg.geometry, opt);
        } catch (BimException e) {
            throw new ConfigException(e.code(), "$.building.bimPath",
                    mask(file) + ": " + e.getMessage());
        }
        for (String w : cfg.bimPlan.warnings) {
            warnings.add("BIM: " + w);
        }
        cfg.grid.nx = cfg.bimPlan.grid.nx();
        cfg.grid.ny = cfg.bimPlan.grid.ny();

        // 配置显式给出的 exitId 优先；其余用几何导出补足，且不超过 simulation.maxExits。
        java.util.Set<String> configured = new java.util.HashSet<String>();
        for (ScenarioConfig.Exit e : cfg.exits) {
            if (e.exitId != null) {
                configured.add(e.exitId);
            }
        }
        int room = cfg.simulation.maxExits - cfg.exits.size();
        for (java.util.Map.Entry<String, List<int[]>> en : cfg.bimPlan.exitCells.entrySet()) {
            if (room <= 0) {
                warnings.add("BIM: derived exit candidates truncated by simulation.maxExits="
                        + cfg.simulation.maxExits);
                break;
            }
            if (configured.contains(en.getKey())) {
                continue;
            }
            ScenarioConfig.Exit e = new ScenarioConfig.Exit();
            e.exitId = en.getKey();
            e.width = 1.0;
            e.enabled = true;
            e.cells = new java.util.ArrayList<int[]>(en.getValue());
            cfg.exits.add(e);
            room--;
        }
    }

    /**
     * V3-8：json-geometry-v1 + blender-plan-v1 sidecar。
     *
     * <p>路径解析复用 {@link #resolveBimPath}（拒绝绝对路径 / '..'，SEC-001）；
     * 结构校验失败返回 CFG-001（$.building.bimPath），不新增冻结 Schema 字段。
     */
    private void loadBlenderPlanBranch(ScenarioConfig cfg, Path baseDir) throws ConfigException {
        String raw = cfg.building.bimPath.trim();
        Path file = resolveBimPath(raw, baseDir);
        cfg.bimFile = file;
        final byte[] bytes;
        final com.masonfire.bim.BlenderPlan plan;
        try {
            bytes = Files.readAllBytes(file);
            plan = mapper.readValue(bytes, com.masonfire.bim.BlenderPlan.class);
        } catch (IOException | RuntimeException e) {
            throw new ConfigException("CFG-001", "$.building.bimPath",
                    mask(file) + ": cannot parse blender plan: " + e.getMessage());
        }
        if (plan == null) {
            throw new ConfigException("CFG-001", "$.building.bimPath", mask(file) + ": empty blender plan");
        }
        String bad = plan.validateAgainst(cfg.grid.nx == null ? -1 : cfg.grid.nx.intValue(),
                cfg.grid.ny == null ? -1 : cfg.grid.ny.intValue(), cfg.grid.cellSizeM);
        if (bad != null) {
            throw new ConfigException("CFG-001", "$.building.bimPath", mask(file) + ": " + bad);
        }
        cfg.geometryPlan = plan;
        cfg.inputHash = GeometryImporter.sha256(bytes);
        warnings.add("模型驱动平面：来自 " + plan.sourceModel + "（" + plan.nx + "×" + plan.ny
                + " @" + plan.cellSizeM + "m，storey=" + plan.storey + "）");
    }

    /**
     * BIM 相对路径解析：拒绝绝对路径 / {@code ..}（SEC-001），
     * 依次在场景文件目录及其祖先、当前工作目录及其祖先中查找。
     */
    private static Path resolveBimPath(String raw, Path baseDir) throws ConfigException {
        String p = raw.replace('\\', '/');
        if (p.startsWith("/") || p.matches("^[A-Za-z]:/.*") || p.contains("..")) {
            throw new ConfigException("SEC-001", "$.building.bimPath",
                    "absolute or traversing BIM path is rejected: " + mask(Paths.get(raw)));
        }
        List<Path> bases = new ArrayList<Path>();
        addAncestors(baseDir, bases);
        addAncestors(Paths.get(".").toAbsolutePath().normalize(), bases);
        java.util.LinkedHashSet<Path> seen = new java.util.LinkedHashSet<Path>();
        for (Path base : bases) {
            Path candidate = base.resolve(p).normalize().toAbsolutePath();
            if (!seen.add(candidate)) {
                continue;
            }
            if (Files.isRegularFile(candidate) && Files.isReadable(candidate)) {
                return candidate;
            }
        }
        throw new ConfigException("CFG-002", "$.building.bimPath",
                "BIM file not found in workspace: " + mask(Paths.get(raw)));
    }

    private static void addAncestors(Path start, List<Path> out) {
        Path cur = start;
        for (int i = 0; i <= 4 && cur != null; i++) {
            out.add(cur);
            cur = cur.getParent();
        }
    }

    /** §7.6 日志脱敏：只保留最后一级目录 + 文件名。 */
    private static String mask(Path p) {
        if (p == null) {
            return "(none)";
        }
        Path name = p.getFileName();
        Path parent = p.getParent();
        String dir = parent == null || parent.getFileName() == null
                ? "" : parent.getFileName().toString() + "/";
        return dir + (name == null ? p.toString() : name.toString());
    }

    private void checkSchemaVersion(String version) throws ConfigException {
        String[] parts = version.split("\\.");
        if (parts.length != 3) {
            throw new ConfigException("CFG-001", "$.schemaVersion", "illegal schemaVersion: " + version);
        }
        int major;
        int minor;
        try {
            major = Integer.parseInt(parts[0]);
            minor = Integer.parseInt(parts[1]);
            Integer.parseInt(parts[2]);
        } catch (NumberFormatException e) {
            throw new ConfigException("CFG-001", "$.schemaVersion", "illegal schemaVersion: " + version);
        }
        if (major != SUPPORTED_MAJOR) {
            throw new ConfigException("CFG-003", "$.schemaVersion",
                    "incompatible major version " + major + ", expected " + SUPPORTED_MAJOR);
        }
        if (minor != SUPPORTED_MINOR) {
            warnings.add("schemaVersion minor differs from supported " + SUPPORTED_MAJOR + "." + SUPPORTED_MINOR
                    + ".x: " + version);
        }
    }

    private void validateSemantics(ScenarioConfig cfg) throws ConfigException {
        // building.gridMax / 硬上限
        int[] gm = cfg.building.gridMax;
        if (gm == null || gm.length != 2 || gm[0] < 1 || gm[1] < 1
                || gm[0] > 500 || gm[1] > 500) {
            throw cfg008("$.building.gridMax", "gridMax must be within [1..500]x[1..500]");
        }
        if (!"ifc-subset-v1".equals(cfg.building.bimFormat)
                && !"json-geometry-v1".equals(cfg.building.bimFormat)) {
            throw new ConfigException("CFG-001", "$.building.bimFormat", "unsupported bimFormat");
        }

        // json-geometry-v1 内联矩形网格必须显式给出 nx/ny；ifc-subset-v1 已由 BIM 推导回填。
        boolean isBim = "ifc-subset-v1".equals(cfg.building.bimFormat);
        if (cfg.grid.nx == null || cfg.grid.ny == null) {
            throw new ConfigException("CFG-001", "$.grid.nx",
                    isBim ? "BIM 2D extraction did not produce a grid" : "grid.nx / grid.ny are required");
        }
        if (cfg.grid.nx < 1 || cfg.grid.nx > 500 || cfg.grid.ny < 1 || cfg.grid.ny > 500) {
            throw cfg008("$.grid", "grid.nx/ny must be within 1..500");
        }
        if (cfg.grid.cellSizeM <= 0) {
            throw cfg008("$.grid.cellSizeM", "cellSizeM must be > 0");
        }

        if (cfg.fire.spreadRate < 0) {
            throw cfg008("$.fire.spreadRate", "spreadRate must be >= 0");
        }
        if (cfg.fire.fireBlockThreshold <= 0 || cfg.fire.fireBlockThreshold > 1) {
            throw cfg008("$.fire.fireBlockThreshold", "fireBlockThreshold must be in (0,1]");
        }

        // 构件化（V1.1）：火焰/烟气 model 由注册表判定，不再硬编码白名单。
        // 本层属 Schema/参数校验，未知 id 沿用 CFG-001；运行期装配（FireModelRegistry.load）抛 MOD-001。
        String fireModelId = (cfg.fire.modelId == null || cfg.fire.modelId.isEmpty())
                ? com.masonfire.fire.FireModelRegistry.DEFAULT_ID : cfg.fire.modelId;
        if (!com.masonfire.fire.FireModelRegistry.isKnown(fireModelId)) {
            throw new ConfigException("CFG-001", "$.fire.modelId", "unsupported fire model: " + fireModelId);
        }
        String smokeModelId = (cfg.smoke.model == null || cfg.smoke.model.isEmpty())
                ? com.masonfire.fire.SmokeModelRegistry.DEFAULT_ID : cfg.smoke.model;
        if (!com.masonfire.fire.SmokeModelRegistry.isKnown(smokeModelId)) {
            throw new ConfigException("CFG-001", "$.smoke.model", "unsupported smoke model: " + smokeModelId);
        }
        if (cfg.smoke.diffusionCoeff <= 0 || cfg.smoke.decayRate < 0
                || cfg.smoke.smokeYield < 0 || cfg.smoke.maxConcentration <= 0) {
            throw cfg008("$.smoke", "smoke parameters out of range");
        }
        if (cfg.simulation.timeStep <= 0 || cfg.simulation.maxSteps < 100 || cfg.simulation.maxTime <= 0) {
            throw cfg008("$.simulation", "simulation parameters out of range");
        }
        // FR-04 稳定性：dt <= 1/(4D + lambda)
        double dtBound = 1.0 / (4.0 * cfg.smoke.diffusionCoeff + cfg.smoke.decayRate);
        if (!"none".equals(smokeModelId) && cfg.simulation.timeStep > dtBound + 1e-12) {
            throw cfg008("$.simulation.timeStep",
                    "dt=" + cfg.simulation.timeStep + " exceeds stability bound 1/(4D+lambda)=" + dtBound);
        }

        // §6.2.10 耦合双阈值（TC-CT-035）
        if (cfg.behavior.smokeBlockThreshold <= cfg.behavior.smokeAvoidThreshold) {
            throw cfg008("$.behavior.smokeBlockThreshold",
                    "smokeBlockThreshold must be > behavior.smokeAvoidThreshold");
        }

        if (cfg.exits.isEmpty()) {
            throw new ConfigException("CFG-001", "$.exits", "at least one exit is required");
        }
        if (cfg.exits.size() > cfg.simulation.maxExits) {
            throw new ConfigException("CFG-011", "$.exits",
                    "exit count " + cfg.exits.size() + " exceeds simulation.maxExits " + cfg.simulation.maxExits);
        }
        Set<String> ids = new HashSet<String>();
        for (ScenarioConfig.Exit e : cfg.exits) {
            if (e.exitId == null || !ids.add(e.exitId)) {
                throw new ConfigException("CFG-001", "$.exits[].exitId", "exitId must be non-empty and unique");
            }
            if (e.cells == null || e.cells.isEmpty()) {
                if (!isBim) {
                    throw new ConfigException("CFG-001", "$.exits[].cells",
                            "json-geometry-v1 requires explicit exit cells");
                }
                continue; // BIM 分支：由 PlanExtractor 导出的出口候选补齐
            }
            for (int[] c : e.cells) {
                if (c == null || c.length != 2 || c[0] < 0 || c[1] < 0
                        || c[0] >= cfg.grid.nx || c[1] >= cfg.grid.ny) {
                    throw new ConfigException("CFG-001", "$.exits[].cells", "exit cell out of grid bounds");
                }
            }
        }

        for (ScenarioConfig.FireSource fs : cfg.fireSources) {
            if (fs.cell == null || fs.cell.length != 2 || fs.cell[0] < 0 || fs.cell[1] < 0
                    || fs.cell[0] >= cfg.grid.nx || fs.cell[1] >= cfg.grid.ny) {
                throw new ConfigException("CFG-001", "$.fireSources[].cell", "fire source cell out of grid bounds");
            }
            if (fs.heatReleaseRate <= 0) {
                throw cfg008("$.fireSources[].heatReleaseRate", "heatReleaseRate must be > 0");
            }
        }

        validateFacilities(cfg);
        validateRescue(cfg);

        if ("explicit".equals(cfg.agents.spawnMode)) {
            if (cfg.agents.spawnCells == null || cfg.agents.spawnCells.size() != cfg.agents.count) {
                throw new ConfigException("CFG-001", "$.agents.spawnCells",
                        "explicit spawnMode requires spawnCells.length == agents.count");
            }
        } else if (!"random".equals(cfg.agents.spawnMode)) {
            throw new ConfigException("CFG-001", "$.agents.spawnMode", "unsupported spawnMode");
        }
    }

    /**
     * FR-13 / FR-14 / FR-16 设施配置校验。
     *
     * <p>未知类型 / 非法 cell / 重复 facilityId → CFG-001；数值越界与单位白名单不符 → CFG-008
     * （AC-13-05：{@code magnitudeUnit} 非该类型允许单位时拒绝启动，设施禁用）。
     */
    private void validateFacilities(ScenarioConfig cfg) throws ConfigException {
        if (cfg.facilities == null) {
            return;
        }
        Set<String> ids = new HashSet<String>();
        for (ScenarioConfig.Facility f : cfg.facilities) {
            String path = "$.facilities[]";
            com.masonfire.facility.FacilityType type = com.masonfire.facility.FacilityType.of(f.type);
            if (type == null) {
                throw new ConfigException("CFG-001", path + ".type", "unsupported facility type: " + f.type);
            }
            if (f.facilityId == null || f.facilityId.isEmpty() || !ids.add(f.facilityId)) {
                throw new ConfigException("CFG-001", path + ".facilityId",
                        "facilityId must be non-empty and unique");
            }
            if (f.cell == null || f.cell.length != 2 || f.cell[0] < 0 || f.cell[1] < 0
                    || f.cell[0] >= cfg.grid.nx || f.cell[1] >= cfg.grid.ny) {
                throw new ConfigException("CFG-001", path + ".cell", "facility cell out of grid bounds");
            }
            if (f.capacity < 0) {
                throw cfg008(path + ".capacity", "capacity must be >= 0");
            }
            if (f.range < 0) {
                throw cfg008(path + ".range", "range must be >= 0");
            }
            if (f.activationTime < 0) {
                throw cfg008(path + ".activationTime", "activationTime must be >= 0");
            }
            if (f.breachSeconds < 0) {
                throw cfg008(path + ".breachSeconds", "breachSeconds must be >= 0");
            }
            if (f.magnitude != null && f.magnitude <= 0) {
                throw cfg008(path + ".magnitude", "magnitude must be > 0");
            }
            String expect = type.expectedUnit();
            if (expect != null && f.magnitudeUnit != null && !expect.equals(f.magnitudeUnit)) {
                throw cfg008(path + ".magnitudeUnit",
                        "magnitudeUnit '" + f.magnitudeUnit + "' not allowed for type '" + f.type
                                + "' (expected '" + expect + "')");
            }
        }
    }

    /** FR-15 救援队参数校验；{@code maxTeams = 0} 时不生成救援队，其余字段不校验。 */
    private void validateRescue(ScenarioConfig cfg) throws ConfigException {
        ScenarioConfig.Rescue r = cfg.rescue;
        if (r == null || r.maxTeams == 0) {
            return;
        }
        if (r.maxTeams < 0 || r.maxTeams > 20) {
            throw cfg008("$.rescue.maxTeams", "maxTeams must be in 0..20");
        }
        if (r.startTime < 0) {
            throw cfg008("$.rescue.startTime", "startTime must be >= 0");
        }
        if (r.searchRadius < 1 || r.searchRadius > 50) {
            throw cfg008("$.rescue.searchRadius", "searchRadius must be in 1..50");
        }
        if (r.searchIntervalSteps < 1 || r.searchIntervalSteps > 200) {
            throw cfg008("$.rescue.searchIntervalSteps", "searchIntervalSteps must be in 1..200");
        }
        if (r.guideDurationSteps < 1 || r.guideDurationSteps > 1000) {
            throw cfg008("$.rescue.guideDurationSteps", "guideDurationSteps must be in 1..1000");
        }
        if (r.spawnTimeoutSteps < 1 || r.spawnTimeoutSteps > 1000) {
            throw cfg008("$.rescue.spawnTimeoutSteps", "spawnTimeoutSteps must be in 1..1000");
        }
        if (r.entryCell == null || r.entryCell.length != 2 || r.entryCell[0] < 0 || r.entryCell[1] < 0
                || r.entryCell[0] >= cfg.grid.nx || r.entryCell[1] >= cfg.grid.ny) {
            throw new ConfigException("CFG-001", "$.rescue.entryCell",
                    "rescue.entryCell required and must be within grid when maxTeams > 0");
        }
    }

    private static ConfigException cfg008(String path, String msg) {
        return new ConfigException("CFG-008", path, msg);
    }

    /** Schema 报错信息中出现参数字段名时，按 §7.5 归为 CFG-008。 */
    private static boolean isParameterViolation(String message) {
        for (String field : PARAMETER_FIELDS) {
            if (message.contains(field)) {
                return true;
            }
        }
        return false;
    }

    /** 递归收集 required 缺失路径（含数组 items、嵌套 properties）。 */
    private static void collectMissing(JsonNode schema, JsonNode data, String path, List<String> out) {
        if (schema == null || !schema.isObject()) {
            return;
        }
        JsonNode req = schema.get("required");
        if (req != null && req.isArray() && data != null && data.isObject()) {
            for (JsonNode r : req) {
                String name = r.asText();
                if (!data.has(name)) {
                    out.add(path + "." + name);
                }
            }
        }
        JsonNode props = schema.get("properties");
        if (props != null && data != null && data.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> it = props.fields();
            while (it.hasNext()) {
                Map.Entry<String, JsonNode> e = it.next();
                JsonNode child = data.get(e.getKey());
                if (child != null) {
                    collectMissing(e.getValue(), child, path + "." + e.getKey(), out);
                }
            }
        }
        JsonNode items = schema.get("items");
        if (items != null && data != null && data.isArray()) {
            for (int i = 0; i < data.size(); i++) {
                collectMissing(items, data.get(i), path + "[" + i + "]", out);
            }
        }
    }

    private static String join(List<String> list) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) {
                sb.append(", ");
            }
            sb.append(list.get(i));
        }
        return sb.toString();
    }

    private static byte[] readAll(InputStream in) throws IOException {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        try {
            while ((n = in.read(buf)) != -1) {
                bos.write(buf, 0, n);
            }
        } finally {
            in.close();
        }
        return bos.toByteArray();
    }
}
