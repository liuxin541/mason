package com.masonfire.llm.review;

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
 * 全楼同场 AI 诊断服务（V1.3+，只读建议）：
 * <ul>
 *   <li>输入：{@code /buildingSummary} 的原始响应 → {@link BuildingReviewDigestBuilder} 紧凑摘要；</li>
 *   <li>调用 LLM 一次生成结构化 JSON 诊断；解析失败时最多再试 1 次（把错误回喂给模型）；</li>
 *   <li>不修改仿真、不落任何可执行动作；只写审计 jsonl（不含 key）到 {@code outRoot/llm-building-review.jsonl}。</li>
 * </ul>
 *
 * <p>与 {@code AnalystService}/{@code SceneGenerator} 一致：无 key 时显式 {@code enabled=false}，
 * 不发起任何网络请求；模型输出只当不可信文本，经 {@link BuildingReviewPrompt.Parser} 白名单规范化。
 */
public final class BuildingReviewService {

    public static final String AUDIT_FILE = "llm-building-review.jsonl";
    private static final int MAX_ATTEMPTS = 2;

    private final LlmClient llm;
    private final Path auditLog;
    private final ObjectMapper mapper = new ObjectMapper();

    public BuildingReviewService(LlmClient llm, Path auditLog) {
        this.llm = llm;
        this.auditLog = auditLog;
    }

    public boolean available() {
        return llm != null && llm.available();
    }

    /** 执行一次诊断；返回给 HTTP 层的完整 JSON（ok/enabled/status/review/error/model/latencyMs/attempts）。 */
    public ObjectNode analyze(String base, ObjectNode digest) {
        ObjectNode out = mapper.createObjectNode();
        out.put("enabled", available());
        out.put("base", base == null ? "teaching-building" : base);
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
            out.put("error", "LLM-006: 缺少全楼摘要，无法诊断");
            out.put("latencyMs", 0).put("attempts", 0);
            audit(out, null);
            return out;
        }

        String lastError = null;
        String model = "";
        int attempts = 0;
        JsonNode lastReply = null;
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            attempts = attempt;
            try {
                LlmRequest req = BuildingReviewPrompt.request(base, digest, lastError);
                LlmReply rep = llm.complete(req);
                if (rep.model != null && !rep.model.isEmpty()) model = rep.model;
                BuildingReviewPrompt.ParseResult pr = BuildingReviewPrompt.Parser.parse(rep.content);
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
        out.put("error", lastError == null ? "LLM-006: 全楼诊断失败" : lastError);
        audit(out, null);
        return out;
    }

    private void audit(ObjectNode out, BuildingReviewPrompt.Parsed parsed) {
        if (auditLog == null) return;
        try {
            ObjectNode line = mapper.createObjectNode();
            line.put("at", Instant.now().toString());
            line.put("base", out.path("base").asText("teaching-building"));
            line.put("ok", out.path("ok").asBoolean(false));
            line.put("status", out.path("status").asText(""));
            line.put("attempts", out.path("attempts").asInt(0));
            line.put("latencyMs", out.path("latencyMs").asLong(0));
            line.put("model", out.path("model").asText(""));
            if (parsed != null) {
                line.put("severity", parsed.severity);
                line.put("summary", parsed.summary);
                line.put("bottlenecks", parsed.bottlenecks.size());
                line.put("recommendations", parsed.recommendations.size());
            }
            if (out.hasNonNull("error")) line.put("error", out.path("error").asText(""));
            if (auditLog.getParent() != null) Files.createDirectories(auditLog.getParent());
            Files.write(auditLog, (line.toString() + "\n").getBytes(StandardCharsets.UTF_8),
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (Exception ignore) {
            // 审计写失败不影响诊断结果
        }
    }
}