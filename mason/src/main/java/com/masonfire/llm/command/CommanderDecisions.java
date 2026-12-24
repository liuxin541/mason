package com.masonfire.llm.command;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.masonfire.llm.advice.Advice;
import com.masonfire.util.TextFiles;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;

/**
 * 指挥决策日志：每次决策一行 JSON，追加到 {@code <runDir>/llm-decisions.jsonl}。
 *
 * <p>为什么要素这么全（step/arm/source/situation/actions[ok,error,why]/dropped/latencyMs/model）：
 * 三臂对照实验要回答「LLM 做对了什么、做错了什么」，事后只能靠这份日志复盘——
 * 既统计采纳/拒绝比例，也能把「同一步、同一份摘要」下的规则决策与 LLM 决策摆在一起对比。
 * 回放一致性测试也以这份文件为准：录制的应答回放后重跑，决策日志必须逐行等价。
 */
public final class CommanderDecisions {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final DateTimeFormatter TS = DateTimeFormatter.ISO_OFFSET_DATE_TIME;

    private CommanderDecisions() {
    }

    /**
     * 构造一条决策记录。
     *
     * @param actionErrors 与 suggested 一一对应：null=落地成功，否则为错误码；传 null 视为全部成功
     * @param error        调用/解析级错误（LLM 失败时非空）；正常为 null
     */
    public static ObjectNode entry(int step, String arm, String source, String situation,
                                   List<Advice.Suggestion> suggested, List<String> actionErrors,
                                   int dropped, long latencyMs, String model, String error) {
        ObjectNode e = MAPPER.createObjectNode();
        e.put("step", step);
        e.put("at", OffsetDateTime.now().format(TS));
        e.put("arm", arm == null ? "" : arm);
        e.put("source", source == null ? (arm == null ? "" : arm) : source);
        e.put("situation", situation == null ? "" : situation);
        ArrayNode arr = e.putArray("actions");
        int applied = 0;
        int n = suggested == null ? 0 : suggested.size();
        for (int i = 0; i < n; i++) {
            Advice.Suggestion s = suggested.get(i);
            String err = (actionErrors != null && i < actionErrors.size()) ? actionErrors.get(i) : null;
            if (err == null) {
                applied++;
            }
            ObjectNode a = arr.addObject();
            a.put("action", s.action);
            ObjectNode p = a.putObject("params");
            if (s.params != null) {
                for (Map.Entry<String, String> en : s.params.entrySet()) {
                    p.put(en.getKey(), en.getValue());
                }
            }
            a.put("ok", err == null);
            if (err != null) {
                a.put("error", err);
            }
            if (s.why != null && !s.why.isEmpty()) {
                a.put("why", s.why);
            }
            if (s.expectedEffect != null && !s.expectedEffect.isEmpty()) {
                a.put("expectedEffect", s.expectedEffect);
            }
            a.put("confidence", s.confidence);
        }
        e.put("actionsApplied", applied);
        e.put("dropped", dropped);
        e.put("latencyMs", latencyMs);
        e.put("model", model == null ? "" : model);
        e.put("ok", error == null);
        if (error != null) {
            e.put("error", error);
        }
        return e;
    }

    /** 追加一行；写失败静默（旁路证据不得影响仿真）。 */
    public static void append(Path file, ObjectNode entry) {
        if (file == null || entry == null) {
            return;
        }
        try {
            if (file.getParent() != null) {
                Files.createDirectories(file.getParent());
            }
            TextFiles.write(file, MAPPER.writeValueAsString(entry) + System.lineSeparator(),
                    StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (Exception ignored) {
            // 决策日志写不进去不影响仿真
        }
    }

    /** 把一组建议压成一行短文本，作为下一次请求里的「上一次决策」记忆。 */
    public static String summarize(List<Advice.Suggestion> suggestions) {
        if (suggestions == null || suggestions.isEmpty()) {
            return "不干预";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < suggestions.size(); i++) {
            if (i > 0) {
                sb.append("；");
            }
            Advice.Suggestion s = suggestions.get(i);
            sb.append(s.action);
            if (s.params != null && !s.params.isEmpty()) {
                sb.append(s.params);
            }
        }
        return sb.toString();
    }
}