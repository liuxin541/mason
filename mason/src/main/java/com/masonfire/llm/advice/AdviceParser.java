package com.masonfire.llm.advice;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 把模型返回的文本解析成 {@link Advice}，并做**不可绕过**的规范化（V1.3）。
 *
 * <p>这一层是「LLM 不能越权」的最后一道闸：
 * <ul>
 *   <li>动作必须在白名单内，未知动作直接丢弃并计入 {@code dropped}；</li>
 *   <li>出口 id 必须在当前摘要的出口表里出现过，编造的出口直接丢弃；</li>
 *   <li>数值夹紧到合法区间（hold steps/period 0..200、quota 0..1、stagger 0|1、scope 枚举）；</li>
 *   <li>解析失败不抛异常：返回 {@code error}，由调用方展示为「分析失败」，不影响仿真。</li>
 * </ul>
 */
public final class AdviceParser {

    public static final Set<String> ACTIONS = Collections.unmodifiableSet(new LinkedHashSet<String>(
            Arrays.asList("guidance", "hold", "blockExit", "clearGuidance", "clearHold")));
    private static final Set<String> SCOPES = new LinkedHashSet<String>(
            Arrays.asList("all", "odd", "even", "smoky", "clean", "queue", "flow"));

    private static final int MAX_SUGGESTIONS = 4;
    private static final int MAX_RISKS = 6;
    private static final int MAX_SITUATION_CHARS = 400;
    private static final int MAX_TEXT_CHARS = 200;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private AdviceParser() {
    }

    /** 解析结果：{@link #ok()} 表示成功；失败时 {@link #error} 带错误码（LLM-006）。 */
    public static final class Result {
        public final Advice advice;
        public final String error;
        /** 因非法（未知动作 / 编造出口 / 缺必填参数）被丢弃的建议条数。 */
        public final int dropped;

        Result(Advice advice, String error, int dropped) {
            this.advice = advice;
            this.error = error;
            this.dropped = dropped;
        }

        public boolean ok() {
            return advice != null;
        }
    }

    public static Result parse(String content, Collection<String> validExitIds) {
        if (content == null || content.trim().isEmpty()) {
            return new Result(null, "LLM-006: 空响应", 0);
        }
        String json = extractJson(content);
        if (json == null) {
            return new Result(null, "LLM-006: 响应中找不到 JSON 对象", 0);
        }
        JsonNode root;
        try {
            root = MAPPER.readTree(json);
        } catch (Exception e) {
            return new Result(null, "LLM-006: JSON 解析失败: " + e.getMessage(), 0);
        }
        if (root == null || !root.isObject()) {
            return new Result(null, "LLM-006: 顶层不是对象", 0);
        }
        Set<String> exits = validExitIds == null ? Collections.<String>emptySet() : new LinkedHashSet<String>(validExitIds);

        String severity = normalizeSeverity(text(root, "severity"));
        String situation = clip(text(root, "situation"), MAX_SITUATION_CHARS);

        List<String> risks = new ArrayList<String>();
        JsonNode risksNode = root.get("risks");
        if (risksNode != null && risksNode.isArray()) {
            for (JsonNode r : risksNode) {
                if (risks.size() >= MAX_RISKS) {
                    break;
                }
                String s = clip(r.asText("").trim(), MAX_TEXT_CHARS);
                if (!s.isEmpty()) {
                    risks.add(s);
                }
            }
        }

        List<Advice.Suggestion> suggestions = new ArrayList<Advice.Suggestion>();
        int dropped = 0;
        JsonNode sugNode = root.get("suggestions");
        if (sugNode != null && sugNode.isArray()) {
            for (JsonNode s : sugNode) {
                if (suggestions.size() >= MAX_SUGGESTIONS) {
                    break;
                }
                if (!s.isObject()) {
                    dropped++;
                    continue;
                }
                String action = canonicalAction(text(s, "action").trim());
                if (action == null) {
                    dropped++;
                    continue;
                }
                JsonNode params = s.get("params");
                Norm norm = normalize(action, params == null || !params.isObject() ? MAPPER.createObjectNode() : params, exits);
                if (norm == null) {
                    dropped++;
                    continue;
                }
                double conf = parseDouble(text(s, "confidence"), 0.5);
                if (Double.isNaN(conf)) {
                    conf = 0.5;
                }
                conf = Math.max(0.0, Math.min(1.0, conf));
                suggestions.add(new Advice.Suggestion(norm.action, norm.params,
                        clip(text(s, "why"), MAX_TEXT_CHARS),
                        clip(text(s, "expectedEffect"), MAX_TEXT_CHARS),
                        Math.round(conf * 100.0) / 100.0));
            }
        }
        return new Result(new Advice(severity, situation, risks, suggestions, clip(content, 4000)), null, dropped);
    }

    /** 动作名大小写不敏感地归一化为规范写法（如 {@code blockexit} → {@code blockExit}）；不在白名单返回 null。 */
    private static String canonicalAction(String raw) {
        if (raw == null || raw.isEmpty()) {
            return null;
        }
        for (String a : ACTIONS) {
            if (a.equalsIgnoreCase(raw)) {
                return a;
            }
        }
        return null;
    }

    /** 规范化后的动作 + 参数。 */
    private static final class Norm {
        final String action;
        final Map<String, String> params;

        Norm(String action, Map<String, String> params) {
            this.action = action;
            this.params = params;
        }
    }

    private static Norm normalize(String action, JsonNode params, Set<String> exits) {
        Map<String, String> out = new LinkedHashMap<String, String>();
        if ("clearGuidance".equals(action) || "clearHold".equals(action)) {
            return new Norm(action, out);
        }
        if ("guidance".equals(action)) {
            String id = text(params, "exitId").trim();
            if (id.isEmpty() || "clear".equalsIgnoreCase(id) || "-1".equals(id) || "none".equalsIgnoreCase(id)) {
                return new Norm("clearGuidance", out);
            }
            if (!exits.contains(id)) {
                return null;
            }
            out.put("exitId", id);
            String id2 = text(params, "exitId2").trim();
            if (!id2.isEmpty() && !"-1".equals(id2) && exits.contains(id2) && !id2.equals(id)) {
                out.put("exitId2", id2);
                double quota = parseDouble(text(params, "quota"), 1.0);
                if (Double.isNaN(quota)) {
                    quota = 1.0;
                }
                quota = Math.max(0.0, Math.min(1.0, quota));
                out.put("quota", formatDouble(quota));
            }
            return new Norm("guidance", out);
        }
        if ("hold".equals(action)) {
            int steps = parseInt(text(params, "steps"), -1);
            if (steps < 0) {
                return null;
            }
            steps = Math.min(steps, 200);
            if (steps == 0) {
                return new Norm("clearHold", out);
            }
            String scope = text(params, "scope").trim().toLowerCase();
            if (!SCOPES.contains(scope)) {
                scope = "all";
            }
            int period = parseInt(text(params, "period"), 0);
            if (period < 0) {
                period = 0;
            }
            period = Math.min(period, 200);
            if (period > 0 && steps > period) {
                period = steps;
            }
            out.put("steps", String.valueOf(steps));
            out.put("scope", scope);
            if (period > 0) {
                out.put("period", String.valueOf(period));
                int stagger = parseInt(text(params, "stagger"), 0);
                out.put("stagger", String.valueOf(stagger == 1 ? 1 : 0));
            }
            return new Norm("hold", out);
        }
        if ("blockExit".equals(action)) {
            String id = text(params, "exitId").trim();
            if (!exits.contains(id)) {
                return null;
            }
            out.put("exitId", id);
            return new Norm("blockExit", out);
        }
        return null;
    }

    /** 去掉 markdown 代码围栏，截取第一个 '{' 到最后一个 '}'。 */
    private static String extractJson(String content) {
        String s = content.trim();
        int fence = s.indexOf("```");
        if (fence >= 0) {
            int nl = s.indexOf('\n', fence + 3);
            if (nl > 0) {
                int end = s.indexOf("```", nl);
                s = end > 0 ? s.substring(nl + 1, end) : s.substring(nl + 1);
            }
        }
        int first = s.indexOf('{');
        int last = s.lastIndexOf('}');
        if (first < 0 || last <= first) {
            return null;
        }
        return s.substring(first, last + 1);
    }

    private static String normalizeSeverity(String raw) {
        String s = raw == null ? "" : raw.trim().toLowerCase();
        if ("critical".equals(s) || "high".equals(s) || "severe".equals(s) || "严重".equals(s)) {
            return Advice.SEVERITY_CRITICAL;
        }
        if ("warning".equals(s) || "warn".equals(s) || "medium".equals(s) || "警示".equals(s)) {
            return Advice.SEVERITY_WARNING;
        }
        return Advice.SEVERITY_INFO;
    }

    private static String text(JsonNode node, String key) {
        if (node == null) {
            return "";
        }
        JsonNode v = node.get(key);
        if (v == null || v.isNull()) {
            return "";
        }
        return v.isTextual() ? v.asText() : v.asText("");
    }

    private static int parseInt(String s, int def) {
        if (s == null || s.trim().isEmpty()) {
            return def;
        }
        try {
            return Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static double parseDouble(String s, double def) {
        if (s == null || s.trim().isEmpty()) {
            return def;
        }
        try {
            double v = Double.parseDouble(s.trim());
            return Double.isNaN(v) || Double.isInfinite(v) ? def : v;
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static String formatDouble(double v) {
        if (v == Math.rint(v)) {
            return String.valueOf((int) v);
        }
        return String.valueOf(Math.round(v * 1000.0) / 1000.0);
    }

    private static String clip(String s, int max) {
        if (s == null) {
            return "";
        }
        String t = s.trim();
        return t.length() <= max ? t : t.substring(0, max) + "…";
    }
}