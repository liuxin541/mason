package com.masonfire.experiment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.masonfire.config.ConfigException;
import com.masonfire.config.ConfigLoader;
import com.masonfire.config.ScenarioConfig;
import com.masonfire.core.SimContext;
import com.masonfire.core.SimEngine;
import com.masonfire.output.RunManifest;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * FR-12 批量实验对接：参数扫描。
 *
 * <p>扫描描述文件（JSON）：
 * <pre>
 * {
 *   "base": "scenarios/m1/m1-smoke-basic.json",
 *   "params": { "agents.count": [10, 20], "fire.spreadRate": [0.0, 0.1] }
 * }
 * </pre>
 *
 * <p>契约：
 * <ol>
 *   <li>每个组合独立运行并各自输出 manifest（AC-12-01：结果数 = 各参数取值数之积）；</li>
 *   <li>扫描参数非法（路径在基准配置中不存在 / 取值列表为空）→ 整体拒绝并指出项（{@code CFG-001}）；</li>
 *   <li>部分失败保留成功结果，失败清单含 {@code errorCode}（AC-12-02）；</li>
 *   <li>同一描述文件重跑结果一致（AC-12-03：configHash 与 environmentDigest 相同）。</li>
 * </ol>
 */
public final class SweepRunner {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private SweepRunner() {
    }

    /** 单个组合的运行记录。 */
    public static final class Record {
        public final int index;
        public final Map<String, Object> params;
        public String manifestId;
        public String configHash;
        public String environmentDigest;
        public String status;

        Record(int index, Map<String, Object> params) {
            this.index = index;
            this.params = params;
        }
    }

    /** 失败项：含错误码与说明（AC-12-02）。 */
    public static final class Failure {
        public final int index;
        public final Map<String, Object> params;
        public final String errorCode;
        public final String message;

        Failure(int index, Map<String, Object> params, String errorCode, String message) {
            this.index = index;
            this.params = params;
            this.errorCode = errorCode;
            this.message = message;
        }
    }

    /** 扫描结果汇总。 */
    public static final class Outcome {
        public final int total;
        public final List<Record> succeeded = new ArrayList<Record>();
        public final List<Failure> failed = new ArrayList<Failure>();
        public Path summaryPath;

        Outcome(int total) {
            this.total = total;
        }

        public boolean allSucceeded() {
            return failed.isEmpty();
        }
    }

    /**
     * 执行扫描。
     *
     * @param sweepFile 扫描描述 JSON
     * @param outRoot   结果根目录
     * @param logDir    日志目录
     * @throws ConfigException 描述文件非法或参数路径不存在（整体拒绝）
     */
    public static Outcome run(Path sweepFile, Path outRoot, Path logDir) throws Exception {
        JsonNode spec = MAPPER.readTree(sweepFile.toFile());
        Path base = resolveBase(sweepFile, spec.path("base").asText(null));
        if (base == null || !Files.exists(base)) {
            throw new ConfigException("CFG-001", "$.base", "sweep base config not found: " + spec.path("base").asText(""));
        }
        JsonNode baseTree = MAPPER.readTree(base.toFile());
        JsonNode paramsNode = spec.path("params");
        if (!paramsNode.isObject() || paramsNode.size() == 0) {
            throw new ConfigException("CFG-001", "$.params", "params must be a non-empty object");
        }

        // 参数校验：路径必须存在于基准配置，取值列表非空（整体拒绝并指出首个非法项）
        List<String> paths = new ArrayList<String>();
        List<List<JsonNode>> values = new ArrayList<List<JsonNode>>();
        Iterator<Map.Entry<String, JsonNode>> it = paramsNode.fields();
        while (it.hasNext()) {
            Map.Entry<String, JsonNode> e = it.next();
            String path = e.getKey();
            if (!pathExists(baseTree, path)) {
                throw new ConfigException("CFG-001", "$.params." + path,
                        "parameter path not found in base config: " + path);
            }
            if (!e.getValue().isArray() || e.getValue().size() == 0) {
                throw new ConfigException("CFG-001", "$.params." + path,
                        "parameter values must be a non-empty array: " + path);
            }
            List<JsonNode> vals = new ArrayList<JsonNode>();
            for (JsonNode v : e.getValue()) {
                vals.add(v);
            }
            paths.add(path);
            values.add(vals);
        }

        List<Map<String, Object>> combos = cartesian(paths, values);
        Path tmpDir = Files.createTempDirectory("mason-sweep-");
        Outcome outcome = new Outcome(combos.size());

        for (int i = 0; i < combos.size(); i++) {
            Map<String, Object> combo = combos.get(i);
            try {
                ObjectNode cfgTree = baseTree.deepCopy();
                for (Map.Entry<String, Object> e : combo.entrySet()) {
                    Object v = e.getValue();
                    JsonNode node = v instanceof JsonNode ? (JsonNode) v : MAPPER.valueToTree(v);
                    setPath(cfgTree, e.getKey(), node);
                }
                Path cfgFile = tmpDir.resolve("sweep-" + i + ".json");
                MAPPER.writeValue(cfgFile.toFile(), cfgTree);

                ConfigLoader loader = new ConfigLoader();
                ScenarioConfig cfg = loader.load(cfgFile);
                try (SimContext ctx = com.masonfire.app.Bootstrap.create(cfg, outRoot, "sweep" + i, logDir)) {
                    SimEngine engine = new SimEngine(ctx);
                    RunManifest m = engine.run();
                    Record r = new Record(i, combo);
                    r.manifestId = m.manifestId;
                    r.configHash = m.configHash;
                    r.environmentDigest = engine.environmentDigest();
                    r.status = m.simulationStatus;
                    outcome.succeeded.add(r);
                }
            } catch (ConfigException ce) {
                outcome.failed.add(new Failure(i, combo, ce.code(), ce.render()));
            } catch (Exception ex) {
                outcome.failed.add(new Failure(i, combo, "SIM-002", String.valueOf(ex.getMessage())));
            }
        }

        outcome.summaryPath = outRoot.resolve("sweep-summary.json");
        writeSummary(outcome, sweepFile, outcome.summaryPath);
        return outcome;
    }

    private static Path resolveBase(Path sweepFile, String base) {
        if (base == null || base.isEmpty()) {
            return null;
        }
        Path p = java.nio.file.Paths.get(base);
        if (p.isAbsolute()) {
            return p;
        }
        // 先按当前工作目录解析，再按描述文件所在目录解析
        Path cwd = java.nio.file.Paths.get("").toAbsolutePath().resolve(p);
        if (Files.exists(cwd)) {
            return cwd;
        }
        Path parent = sweepFile.toAbsolutePath().getParent();
        return parent == null ? p : parent.resolve(p);
    }

    private static boolean pathExists(JsonNode root, String dotted) {
        JsonNode cur = root;
        for (String seg : dotted.split("\\.")) {
            if (cur == null || !cur.isObject() || !cur.has(seg)) {
                return false;
            }
            cur = cur.get(seg);
        }
        return true;
    }

    private static void setPath(ObjectNode root, String dotted, JsonNode value) {
        String[] segs = dotted.split("\\.");
        JsonNode cur = root;
        for (int i = 0; i < segs.length - 1; i++) {
            cur = cur.get(segs[i]);
        }
        ((ObjectNode) cur).set(segs[segs.length - 1], value);
    }

    private static List<Map<String, Object>> cartesian(List<String> paths, List<List<JsonNode>> values) {
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>();
        out.add(new LinkedHashMap<String, Object>());
        for (int k = 0; k < paths.size(); k++) {
            List<Map<String, Object>> next = new ArrayList<Map<String, Object>>();
            for (Map<String, Object> prefix : out) {
                for (JsonNode v : values.get(k)) {
                    Map<String, Object> m = new LinkedHashMap<String, Object>(prefix);
                    m.put(paths.get(k), v);
                    next.add(m);
                }
            }
            out = next;
        }
        return out;
    }

    private static void writeSummary(Outcome o, Path sweepFile, Path summaryPath) throws Exception {
        ObjectNode root = MAPPER.createObjectNode();
        root.put("sweepFile", sweepFile.toString());
        root.put("total", o.total);
        root.put("succeeded", o.succeeded.size());
        root.put("failed", o.failed.size());
        ArrayNode ok = root.putArray("results");
        for (Record r : o.succeeded) {
            ObjectNode n = ok.addObject();
            n.put("index", r.index);
            n.set("params", MAPPER.valueToTree(r.params));
            n.put("manifestId", r.manifestId);
            n.put("configHash", r.configHash);
            n.put("environmentDigest", r.environmentDigest);
            n.put("status", r.status);
        }
        ArrayNode bad = root.putArray("failures");
        for (Failure f : o.failed) {
            ObjectNode n = bad.addObject();
            n.put("index", f.index);
            n.set("params", MAPPER.valueToTree(f.params));
            n.put("errorCode", f.errorCode);
            n.put("message", f.message);
        }
        if (summaryPath.getParent() != null) {
            Files.createDirectories(summaryPath.getParent());
        }
        ObjectMapper pretty = new ObjectMapper();
        pretty.enable(SerializationFeature.INDENT_OUTPUT);
        pretty.writeValue(summaryPath.toFile(), root);
    }
}
