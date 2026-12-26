package com.masonfire.llm.debrief;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.masonfire.llm.LlmClient;
import com.masonfire.llm.LlmException;
import com.masonfire.llm.LlmReply;
import com.masonfire.llm.LlmRequest;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;

/**
 * 仿真复盘报告服务（V3-15，只读）：
 * <ul>
 *   <li>输入：当前/最近一次运行的复盘摘要（{@link DebriefDigestBuilder} 产出）；</li>
 *   <li>调用 LLM 生成结构化 JSON 复盘；解析失败最多再试 1 次（把错误回喂给模型）；</li>
 *   <li>不修改仿真、不落任何可执行动作；审计写 {@code outRoot/llm-debrief.jsonl}（不含 key）。</li>
 * </ul>
 *
 * <p>无 key 时显式 {@code enabled=false} 且零网络调用；模型输出经 {@link DebriefPrompt.Parser} 白名单规范化。
 */
public final class DebriefService {

    public static final String AUDIT_FILE = "llm-debrief.jsonl";
    private static final int MAX_ATTEMPTS = 2;

    private final LlmClient llm;
    private final Path auditLog;
    private final ObjectMapper mapper = new ObjectMapper();

    public DebriefService(LlmClient llm, Path auditLog) {
        this.llm = llm;
        this.auditLog = auditLog;
    }

    public boolean available() {
        return llm != null && llm.available();
    }

    /** 执行一次复盘；返回给 HTTP 层的完整 JSON（ok/enabled/status/review/error/model/latencyMs/attempts）。 */
    public ObjectNode analyze(String scenarioId, ObjectNode digest) {
        ObjectNode out = mapper.createObjectNode();
        out.put("enabled", available());
        out.put("scenarioId", scenarioId == null ? "" : scenarioId);
        long t0 = System.currentTimeMillis();
        if (!available()) {
            out.put("ok", false).put("status", "disabled");
            out.put("error", "LLM-001: 未配置 LLM（请在 config/llm.properties 中配置 apiKey）");
            out.put("latencyMs", 0).put("attempts", 0);
            audit(out, null);
            return out;
        }
        if (digest == null) {
            out.put("ok", false).put("status", "error");
            out.put("error", "LLM-006: 缺少复盘摘要，无法生成复盘");
            out.put("latencyMs", 0).put("attempts", 0);
            audit(out, null);
            return out;
        }

        String lastError = null;
        String model = "";
        int attempts = 0;
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            attempts = attempt;
            try {
                LlmRequest req = DebriefPrompt.request(digest, lastError);
                LlmReply rep = llm.complete(req);
                if (rep.model != null && !rep.model.isEmpty()) model = rep.model;
                DebriefPrompt.ParseResult pr = DebriefPrompt.Parser.parse(rep.content);
                if (pr.ok) {
                    long ms = System.currentTimeMillis() - t0;
                    out.put("ok", true).put("status", "ok");
                    out.put("latencyMs", ms).put("attempts", attempts).put("model", model);
                    ObjectNode review = out.putObject("review");
                    pr.parsed.writeTo(review);
                    audit(out, pr.parsed);
                    return out;
                }
                lastError = pr.error;
            } catch (LlmException e) {
                lastError = e.code() + ": " + e.getMessage();
                break; // 网络/超时类失败不连续重试，避免双倍等待
            } catch (RuntimeException e) {
                lastError = "LLM-006: " + e.getMessage();
                break;
            }
        }
        long ms = System.currentTimeMillis() - t0;
        out.put("ok", false).put("status", "error");
        out.put("latencyMs", ms).put("attempts", attempts).put("model", model);
        out.put("error", lastError == null ? "LLM-006: 复盘生成失败" : lastError);
        audit(out, null);
        return out;
    }

    private void audit(ObjectNode out, DebriefPrompt.Parsed parsed) {
        if (auditLog == null) return;
        try {
            ObjectNode line = mapper.createObjectNode();
            line.put("at", Instant.now().toString());
            line.put("scenarioId", out.path("scenarioId").asText(""));
            line.put("ok", out.path("ok").asBoolean(false));
            line.put("status", out.path("status").asText(""));
            line.put("attempts", out.path("attempts").asInt(0));
            line.put("latencyMs", out.path("latencyMs").asLong(0));
            line.put("model", out.path("model").asText(""));
            if (parsed != null) {
                line.put("verdict", parsed.verdict);
                line.put("summary", parsed.summary);
                line.put("strengths", parsed.strengths.size());
                line.put("problems", parsed.problems.size());
                line.put("recommendations", parsed.recommendations.size());
                line.put("nextExperiments", parsed.nextExperiments.size());
            }
            if (out.hasNonNull("error")) line.put("error", out.path("error").asText(""));
            if (auditLog.getParent() != null) Files.createDirectories(auditLog.getParent());
            Files.write(auditLog, (line.toString() + "\n").getBytes(StandardCharsets.UTF_8),
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (Exception ignore) {
            // 审计写失败不影响复盘结果
        }
    }
}