package com.masonfire.llm.advice;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 一次「AI 态势分析」的结构化结果（V1.3）。
 *
 * <p>只承载**建议**，不执行任何动作：是否采纳由人决定（前端「一键采纳」→ 既有 controller 接口）。
 * 所有字段都经过 {@link AdviceParser} 规范化：动作在白名单内、参数在合法区间内、
 * 出口 id 必须是当前摘要里出现过的。
 */
public final class Advice {

    public static final String SEVERITY_INFO = "info";
    public static final String SEVERITY_WARNING = "warning";
    public static final String SEVERITY_CRITICAL = "critical";

    public final String severity;
    /** 一句话态势结论（模型生成，只应引用摘要里的事实）。 */
    public final String situation;
    public final List<String> risks;
    public final List<Suggestion> suggestions;
    /** 模型原始文本（审计用；不进入展示 JSON）。 */
    public final String raw;

    public Advice(String severity, String situation, List<String> risks, List<Suggestion> suggestions, String raw) {
        this.severity = severity;
        this.situation = situation == null ? "" : situation;
        this.risks = Collections.unmodifiableList(new ArrayList<String>(risks));
        this.suggestions = Collections.unmodifiableList(new ArrayList<Suggestion>(suggestions));
        this.raw = raw == null ? "" : raw;
    }

    /** 一条可采纳的干预建议（动作名 + 规范化后的参数）。 */
    public static final class Suggestion {
        /** 白名单动作：guidance / hold / blockExit / clearGuidance / clearHold，见 {@link AdviceParser#ACTIONS}。 */
        public final String action;
        /** 规范化后的参数（值一律字符串，便于直接传给 controller 的字符串入参）。 */
        public final Map<String, String> params;
        public final String why;
        public final String expectedEffect;
        public final double confidence;

        public Suggestion(String action, Map<String, String> params, String why, String expectedEffect, double confidence) {
            this.action = action;
            this.params = Collections.unmodifiableMap(new LinkedHashMap<String, String>(params));
            this.why = why == null ? "" : why;
            this.expectedEffect = expectedEffect == null ? "" : expectedEffect;
            this.confidence = confidence;
        }

        public String param(String key) {
            return params.get(key);
        }
    }

    private static final ObjectMapper MAPPER = new ObjectMapper();

    public ObjectNode toJson() {
        ObjectNode root = MAPPER.createObjectNode();
        root.put("severity", severity);
        root.put("situation", situation);
        ArrayNode rs = root.putArray("risks");
        for (String r : risks) {
            rs.add(r);
        }
        ArrayNode ss = root.putArray("suggestions");
        for (Suggestion s : suggestions) {
            ObjectNode sn = ss.addObject();
            sn.put("action", s.action);
            ObjectNode p = sn.putObject("params");
            for (Map.Entry<String, String> e : s.params.entrySet()) {
                p.put(e.getKey(), e.getValue());
            }
            sn.put("why", s.why);
            sn.put("expectedEffect", s.expectedEffect);
            sn.put("confidence", s.confidence);
        }
        return root;
    }
}