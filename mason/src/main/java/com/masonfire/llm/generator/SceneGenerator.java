package com.masonfire.llm.generator;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.masonfire.config.ConfigException;
import com.masonfire.config.ConfigLoader;
import com.masonfire.config.ScenarioConfig;
import com.masonfire.llm.LlmClient;
import com.masonfire.llm.LlmException;
import com.masonfire.llm.LlmReply;
import com.masonfire.llm.LlmRequest;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.stream.Stream;

/**
 * V1.3 M5：LLM 场景生成器——按用户自然语言需求产出可加载的 ScenarioConfig JSON。
 *
 * <p>核心是「生成 → 校验 → 把错误原样回喂 → 重试」的闭环（默认最多 3 轮）：
 * <ul>
 *   <li>模型输出视为不可信文本：先剥掉代码块围栏、只取第一个 {@code {} 到最后一个 {@code }}；</li>
 *   <li>校验不在提示词里完成，而是真正交给 {@link ConfigLoader#load(byte[], String)}（schema + 跨字段语义）；</li>
 *   <li>可选的 {@link ModuleValidator} 再查智能体模块注册表（未知模块 / 版本不匹配），避免生成的场景一加载就 MOD-001/002；</li>
 *   <li>校验通过才落盘到 {@code <outDir>/<scenarioId>.json}，失败不写半成品文件。</li>
 * </ul>
 *
 * <p>和另外两个 LLM 能力一致：未配置 key 时 {@link #available()} 为 false，{@link #generate} 直接返回错误、不发起调用。
 */
public final class SceneGenerator {

    /** 模块注册表校验回调（由应用层注入，保持 llm 包不依赖领域包）。返回 null 表示通过。 */
    public interface ModuleValidator {
        String check(ScenarioConfig cfg);
    }

    private static final ObjectMapper MAPPER = new ObjectMapper();
    public static final int DEFAULT_MAX_ROUNDS = 3;

    /** 一次生成尝试（一轮模型调用）的摘要。 */
    public static final class Attempt {
        public final int round;
        public final boolean ok;
        public final String error;
        public final long latencyMs;
        public final String model;

        Attempt(int round, boolean ok, String error, long latencyMs, String model) {
            this.round = round;
            this.ok = ok;
            this.error = error;
            this.latencyMs = latencyMs;
            this.model = model == null ? "" : model;
        }

        ObjectNode toJson() {
            ObjectNode o = MAPPER.createObjectNode();
            o.put("round", round);
            o.put("ok", ok);
            if (error != null) {
                o.put("error", error);
            }
            o.put("latencyMs", latencyMs);
            o.put("model", model);
            return o;
        }
    }

    /** 一次生成任务的结果。 */
    public static final class Result {
        public boolean ok;
        public String scenarioId = "";
        /** 落盘文件名（如 {@code generated-office-01.json}）；失败时为空串。 */
        public String file = "";
        public int attempts;
        public String error;
        public long latencyMs;
        public String model = "";
        public final List<Attempt> history = new ArrayList<Attempt>();

        public ObjectNode toJson() {
            ObjectNode o = MAPPER.createObjectNode();
            o.put("ok", ok);
            if (scenarioId != null && !scenarioId.isEmpty()) {
                o.put("scenarioId", scenarioId);
            }
            if (file != null && !file.isEmpty()) {
                o.put("file", file);
            }
            o.put("attempts", attempts);
            o.put("latencyMs", latencyMs);
            o.put("model", model);
            if (error != null) {
                o.put("error", error);
            }
            ArrayNode h = o.putArray("history");
            for (Attempt a : history) {
                h.add(a.toJson());
            }
            return o;
        }
    }

    private final LlmClient llm;
    private final ConfigLoader loader;
    private final Path outDir;
    private final int maxRounds;
    private final ModuleValidator moduleValidator;

    public SceneGenerator(LlmClient llm, ConfigLoader loader, Path outDir, int maxRounds, ModuleValidator moduleValidator) {
        this.llm = llm;
        this.loader = loader;
        this.outDir = outDir;
        this.maxRounds = Math.max(1, maxRounds);
        this.moduleValidator = moduleValidator;
    }

    public boolean available() {
        return llm != null && llm.available();
    }

    public Path outDir() {
        return outDir;
    }

    /** 从模型输出中提取 JSON 对象文本（剥代码围栏；取首 {@code {} 到末 {@code }}）；找不到返回 null。 */
    public static String extractJson(String content) {
        if (content == null) {
            return null;
        }
        int s = content.indexOf('{');
        int e = content.lastIndexOf('}');
        if (s < 0 || e <= s) {
            return null;
        }
        return content.substring(s, e + 1).trim();
    }

    /**
     * 按需求生成一份场景；同步调用模型（最多 maxRounds 轮）。
     *
     * <p>线程安全说明：本方法本身无共享可变状态，但同一实例并发调用会共享 LlmClient 的调用预算；
     * 服务端串行使用（单线程 HTTP 处理即可满足）。
     */
    public Result generate(String requirement) {
        Result r = new Result();
        if (!available()) {
            r.error = "LLM 未配置：请在项目根目录 config/llm.properties 写 apiKey（或设置环境变量 " + com.masonfire.llm.LlmConfig.ENV_API_KEY + "）后重启服务";
            return r;
        }
        String reqText = requirement == null ? "" : requirement.trim();
        if (reqText.isEmpty()) {
            r.error = "需求不能为空";
            return r;
        }
        if (reqText.length() > 2000) {
            reqText = reqText.substring(0, 2000);
        }
        String prevJson = null;
        String prevErr = null;
        long total = 0L;
        for (int round = 1; round <= maxRounds; round++) {
            r.attempts = round;
            LlmRequest req = ScenarioPrompt.request(reqText, prevJson, prevErr);
            long t0 = System.nanoTime();
            LlmReply reply;
            try {
                reply = llm.complete(req);
            } catch (LlmException le) {
                long lat = (System.nanoTime() - t0) / 1_000_000L;
                total += lat;
                String err = le.code() + ": " + le.getMessage();
                r.history.add(new Attempt(round, false, err, lat, ""));
                r.error = err;
                r.latencyMs = total;
                return r;
            } catch (RuntimeException re) {
                long lat = (System.nanoTime() - t0) / 1_000_000L;
                total += lat;
                String err = "LLM-ERR: " + re;
                r.history.add(new Attempt(round, false, err, lat, ""));
                r.error = err;
                r.latencyMs = total;
                return r;
            }
            long lat = reply.latencyMs > 0 ? reply.latencyMs : (System.nanoTime() - t0) / 1_000_000L;
            total += lat;
            r.model = reply.model == null ? "" : reply.model;

            String json = extractJson(reply.content);
            if (json == null) {
                String err = "模型输出中没有 JSON 对象";
                r.history.add(new Attempt(round, false, err, lat, r.model));
                prevJson = reply.content;
                prevErr = err;
                continue;
            }
            ScenarioConfig cfg;
            try {
                cfg = loader.load(json.getBytes(StandardCharsets.UTF_8), "generated-r" + round);
            } catch (ConfigException ce) {
                String err = ce.getMessage();
                r.history.add(new Attempt(round, false, err, lat, r.model));
                prevJson = json;
                prevErr = err;
                continue;
            }
            if (moduleValidator != null) {
                String modErr = moduleValidator.check(cfg);
                if (modErr != null) {
                    r.history.add(new Attempt(round, false, modErr, lat, r.model));
                    prevJson = json;
                    prevErr = modErr;
                    continue;
                }
            }
            try {
                String safe = safeId(cfg.scenarioId);
                Files.createDirectories(outDir);
                String pretty = prettyJson(json);
                Files.write(outDir.resolve(safe + ".json"), pretty.getBytes(StandardCharsets.UTF_8));
                r.history.add(new Attempt(round, true, null, lat, r.model));
                r.ok = true;
                r.scenarioId = safe;
                r.file = safe + ".json";
                r.latencyMs = total;
                r.error = null;
                return r;
            } catch (IOException io) {
                String err = "写入生成场景失败: " + io.getMessage();
                r.history.add(new Attempt(round, false, err, lat, r.model));
                r.error = err;
                r.latencyMs = total;
                return r;
            }
        }
        r.latencyMs = total;
        r.error = "共尝试 " + maxRounds + " 轮仍未通过校验，最后错误：" + (prevErr == null ? "未知" : prevErr);
        return r;
    }

    /** 列出已生成场景文件名（按名称排序）。 */
    public List<String> listGenerated() {
        List<String> out = new ArrayList<String>();
        if (outDir == null || !Files.isDirectory(outDir)) {
            return out;
        }
        try (Stream<Path> s = Files.list(outDir)) {
            s.filter(p -> p.toString().endsWith(".json"))
                    .map(p -> p.getFileName().toString())
                    .sorted()
                    .forEach(out::add);
        } catch (IOException ignored) {
            return Collections.emptyList();
        }
        return out;
    }

    private static String prettyJson(String json) throws IOException {
        JsonNode n = MAPPER.readTree(json);
        return MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(n) + "\n";
    }

    /** 把 scenarioId 归一成安全文件名（只留字母数字与 . _ -；其余替换为 -）。 */
    static String safeId(String id) {
        String s = id == null ? "" : id.trim();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_' || c == '-' || c == '.') {
                sb.append(c);
            } else {
                sb.append('-');
            }
        }
        String out = sb.toString();
        while (out.startsWith(".") || out.startsWith("-")) {
            out = out.substring(1);
        }
        if (out.isEmpty()) {
            return "generated";
        }
        if (out.length() > 64) {
            out = out.substring(0, 64);
        }
        return out;
    }
}