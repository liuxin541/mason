package com.masonfire.analysis;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.networknt.schema.JsonSchema;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SpecVersion;
import com.networknt.schema.ValidationMessage;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * FR-17 干预效果分析：有/无设施场景的指标对比报告。
 *
 * <p>一致性前提（AC-17-02）：两次运行必须共享同一「场景身份」——{@code seed}、
 * {@code spawnSeed}、{@code epsMetric}、同一智能体模块，且轨迹初始帧的 Agent 布局
 * （agentId → cell）一致；否则拒绝生成（{@code CMP-001}）。
 *
 * <p><b>为何不以 {@code inputHash} 判等</b>：{@code inputHash} 覆盖整份配置（含
 * {@code facilities} / {@code rescue}），而 FR-17 的自变量正是干预配置——若以
 * {@code inputHash} 为准，「有/无设施」对比会被 100% 拒绝，功能不可用。因此干预差异
 * 视为自变量，记录在 {@code applicability}（{@code configHashA/B}、
 * {@code interventionChanged}）供审计；只有场景身份不一致才拒绝。
 *
 * <p>缺失指标（值为 null、空对象或字段不存在）标记为 {@code "N/A"}（AC-17-03），不参与 delta。
 * 报告本身通过 {@code docs/spec/compare-report.schema.json} 校验（AC-17-01）。
 */
public final class CompareReport {

    private static final String SPEC_RESOURCE = "/spec/compare-report.schema.json";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private CompareReport() {
    }

    /** 构建对比报告对象（不写盘）。 */
    public static ObjectNode build(Path outputA, Path outputB) throws Exception {
        JsonNode a = readOutput(outputA);
        JsonNode b = readOutput(outputB);
        checkComparable(a, b, outputA, outputB);

        ObjectNode report = MAPPER.createObjectNode();
        report.put("reportVersion", "1.0");
        report.put("scenarioA", scenarioName(a));
        report.put("scenarioB", scenarioName(b));
        report.put("manifestA", a.path("runManifest").path("manifestId").asText(""));
        report.put("manifestB", b.path("runManifest").path("manifestId").asText(""));
        report.put("inputHash", a.path("runManifest").path("inputHash").asText(""));
        report.put("seed", a.path("runManifest").path("seed").asInt(0));

        JsonNode ma = a.path("metrics");
        JsonNode mb = b.path("metrics");
        Set<String> keys = new LinkedHashSet<String>();
        ma.fieldNames().forEachRemaining(keys::add);
        mb.fieldNames().forEachRemaining(keys::add);
        keys.remove("incomplete");

        ObjectNode metrics = report.putObject("metrics");
        boolean anyMissing = false;
        for (String key : keys) {
            ObjectNode row = metrics.putObject(key);
            JsonNode va = ma.get(key);
            JsonNode vb = mb.get(key);
            boolean naA = isMissing(va);
            boolean naB = isMissing(vb);
            row.set("a", va == null ? MAPPER.nullNode() : va);
            row.set("b", vb == null ? MAPPER.nullNode() : vb);
            if (naA || naB) {
                anyMissing = true;
                row.put("status", "N/A");
                row.set("delta", MAPPER.nullNode());
            } else if (va.isNumber() && vb.isNumber()) {
                row.put("status", "ok");
                row.put("delta", vb.asDouble() - va.asDouble());
            } else {
                row.put("status", "ok");
                row.set("delta", MAPPER.nullNode());
            }
        }
        report.put("incomplete", anyMissing);
        ObjectNode applicability = report.putObject("applicability");
        String hashA = a.path("runManifest").path("configHash").asText("");
        String hashB = b.path("runManifest").path("configHash").asText("");
        applicability.put("configHashA", hashA);
        applicability.put("configHashB", hashB);
        applicability.put("interventionChanged", !hashA.equals(hashB));
        applicability.put("outputHashA", a.path("runManifest").path("inputHash").asText(""));
        applicability.put("outputHashB", b.path("runManifest").path("inputHash").asText(""));
        applicability.put("note", "对比仅适用于同一场景身份（scenarioId/seed/epsMetric/module）的运行；"
                + "facilities/rescue 视为干预自变量，configHash 差异记录在 applicability 中供审计。"
                + "指标口径见 PRD §7.3 指标字典。");
        validate(report);
        return report;
    }

    /** 构建并写盘，返回报告路径。 */
    public static Path write(Path outputA, Path outputB, Path outFile) throws Exception {
        ObjectNode report = build(outputA, outputB);
        ObjectMapper pretty = new ObjectMapper();
        pretty.enable(SerializationFeature.INDENT_OUTPUT);
        if (outFile.getParent() != null) {
            Files.createDirectories(outFile.getParent());
        }
        pretty.writeValue(outFile.toFile(), report);
        return outFile;
    }

    /**
     * 从 manifestId 还原 scenarioId：{@code <scenarioId>-<configHash8>[-<tag>]}。
     * manifest 本身不存 scenarioId（§7.2 字段集冻结），故在报告侧按约定还原。
     */
    private static String scenarioName(JsonNode output) {
        String id = output.path("runManifest").path("manifestId").asText("");
        String[] parts = id.split("-");
        for (int i = 1; i < parts.length; i++) {
            if (parts[i].matches("[0-9a-f]{8}")) {
                StringBuilder sb = new StringBuilder();
                for (int k = 0; k < i; k++) {
                    if (k > 0) {
                        sb.append('-');
                    }
                    sb.append(parts[k]);
                }
                return sb.toString();
            }
        }
        return id;
    }

    private static JsonNode readOutput(Path p) throws AnalysisException {
        try {
            if (!Files.exists(p)) {
                throw new AnalysisException("CMP-002", "output.json not found: " + p);
            }
            return MAPPER.readTree(p.toFile());
        } catch (AnalysisException e) {
            throw e;
        } catch (Exception e) {
            throw new AnalysisException("CMP-002", "cannot read " + p + ": " + e.getMessage());
        }
    }

    /** AC-17-02：场景身份（seed / spawnSeed / ε_metric / 模块 / 初始布局）必须一致，否则拒绝。 */
    private static void checkComparable(JsonNode a, JsonNode b, Path pa, Path pb) throws AnalysisException {
        JsonNode ma = a.path("runManifest");
        JsonNode mb = b.path("runManifest");
        if (ma.path("seed").asLong(Long.MIN_VALUE) != mb.path("seed").asLong(Long.MAX_VALUE)) {
            throw new AnalysisException("CMP-001",
                    "seed differs between " + pa + " and " + pb + "; 场景不一致，拒绝生成对比报告");
        }
        if (!ma.path("spawnSeed").asText("").equals(mb.path("spawnSeed").asText(""))) {
            throw new AnalysisException("CMP-001",
                    "spawnSeed differs between " + pa + " and " + pb + "; 初始位置不可比");
        }
        if (Math.abs(ma.path("epsMetric").asDouble(-1) - mb.path("epsMetric").asDouble(-2)) > 1e-12) {
            throw new AnalysisException("CMP-001",
                    "epsMetric differs between " + pa + " and " + pb + "; 复现口径不一致");
        }
        String modA = ma.path("agentModuleId").asText("") + "@" + ma.path("agentModuleVersion").asText("");
        String modB = mb.path("agentModuleId").asText("") + "@" + mb.path("agentModuleVersion").asText("");
        if (!modA.equals(modB)) {
            throw new AnalysisException("CMP-001",
                    "agent module differs (" + modA + " vs " + modB + "); 行为模型不可比");
        }
        Set<String> layoutA = initialLayout(a);
        Set<String> layoutB = initialLayout(b);
        if (!layoutA.isEmpty() && !layoutB.isEmpty() && !layoutA.equals(layoutB)) {
            throw new AnalysisException("CMP-001",
                    "initial agent layout differs (" + layoutA.size() + " vs " + layoutB.size()
                            + " agents); 场景不一致，拒绝生成对比报告");
        }
    }

    /**
     * 轨迹首个 step 的 {@code agentId@ix,iy} 集合 —— 场景身份的可观测证据。
     * 轨迹缺失时返回空集（不据此拒绝，交由 seed/spawnSeed 约束）。
     */
    private static Set<String> initialLayout(JsonNode output) {
        Set<String> cells = new LinkedHashSet<String>();
        JsonNode traj = output.path("trajectory");
        if (!traj.isArray() || traj.size() == 0) {
            return cells;
        }
        int firstStep = traj.get(0).path("step").asInt(Integer.MIN_VALUE);
        for (JsonNode row : traj) {
            if (row.path("step").asInt(Integer.MIN_VALUE) != firstStep) {
                continue;
            }
            String id = row.path("agentId").asText("");
            if (id.startsWith("rescue-")) {
                continue; // 救援队属干预侧，不参与场景身份
            }
            JsonNode cell = row.path("cell");
            if (cell.isArray() && cell.size() == 2) {
                cells.add(id + "@" + cell.get(0).asInt() + "," + cell.get(1).asInt());
            }
        }
        return cells;
    }

    private static boolean isMissing(JsonNode v) {
        return v == null || v.isNull() || (v.isObject() && v.size() == 0);
    }

    /** AC-17-01：报告必须通过冻结 Schema 校验。 */
    public static void validate(ObjectNode report) throws AnalysisException {
        try {
            InputStream in = CompareReport.class.getResourceAsStream(SPEC_RESOURCE);
            if (in == null) {
                throw new AnalysisException("CMP-003", "compare report schema missing: " + SPEC_RESOURCE);
            }
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) {
                bos.write(buf, 0, n);
            }
            in.close();
            JsonSchema schema = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V7)
                    .getSchema(new String(bos.toByteArray(), StandardCharsets.UTF_8));
            Set<ValidationMessage> errors = schema.validate(report);
            if (errors != null && !errors.isEmpty()) {
                StringBuilder sb = new StringBuilder("compare report schema failed: ");
                int i = 0;
                for (ValidationMessage m : errors) {
                    if (i++ > 0) {
                        sb.append("; ");
                    }
                    sb.append(m.getMessage());
                }
                throw new AnalysisException("CMP-003", sb.toString());
            }
        } catch (AnalysisException e) {
            throw e;
        } catch (Exception e) {
            throw new AnalysisException("CMP-003", "compare report schema error: " + e.getMessage());
        }
    }
}
