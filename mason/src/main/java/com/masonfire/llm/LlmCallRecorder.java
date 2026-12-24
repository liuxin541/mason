package com.masonfire.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;

/**
 * LLM 调用录制器（V1.3）：每次调用追加一行 JSON 到 jsonl（{@code llm-calls.jsonl}）。
 *
 * <p>记录的是「当时到底问了什么、答了什么、成没成」——这是回放（{@link ReplayLlmClient}）与
 * 事后审计的唯一依据。**不记录 API key**。
 *
 * <p>成功行：{@code {seq, kind, step, at, model, requestHash, system, user, ok:true, content, latencyMs, promptTokens, completionTokens}}；
 * 失败行：{@code {..., ok:false, errorCode, error, latencyMs}}。
 */
public final class LlmCallRecorder {

    private final Path file;
    private final ObjectMapper mapper = new ObjectMapper();
    private int seq = 0;

    public LlmCallRecorder(Path file) {
        this.file = file;
    }

    public Path file() {
        return file;
    }

    public synchronized void recordSuccess(LlmRequest req, LlmReply reply) {
        ObjectNode n = base(req);
        n.put("ok", true);
        n.put("content", reply.content);
        n.put("model", reply.model);
        n.put("latencyMs", reply.latencyMs);
        n.put("promptTokens", reply.promptTokens);
        n.put("completionTokens", reply.completionTokens);
        append(n);
    }

    public synchronized void recordFailure(LlmRequest req, LlmException e, long latencyMs) {
        ObjectNode n = base(req);
        n.put("ok", false);
        n.put("errorCode", e.code());
        n.put("error", e.getMessage() == null ? "" : e.getMessage());
        n.put("latencyMs", latencyMs);
        append(n);
    }

    private ObjectNode base(LlmRequest req) {
        ObjectNode n = mapper.createObjectNode();
        n.put("seq", ++seq);
        n.put("kind", req.kind);
        n.put("step", req.step);
        n.put("at", OffsetDateTime.now().format(DateTimeFormatter.ISO_OFFSET_DATE_TIME));
        n.put("requestHash", req.fingerprint());
        n.put("system", req.system);
        n.put("user", req.user);
        n.put("temperature", req.temperature);
        n.put("maxTokens", req.maxTokens);
        return n;
    }

    private void append(ObjectNode n) {
        try {
            if (file.getParent() != null) {
                Files.createDirectories(file.getParent());
            }
            String line = mapper.writeValueAsString(n) + "\n";
            Files.write(file, line.getBytes(StandardCharsets.UTF_8),
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            // 录制失败不影响主流程：只在 stderr 留痕（不打印提示词内容）
            System.err.println("llm call record failed: " + e.getClass().getSimpleName() + " " + e.getMessage());
        }
    }

    /** 读取录制文件的行（供回放/审计/测试）。 */
    public static java.util.List<JsonNode> readAll(Path file) throws IOException {
        ObjectMapper m = new ObjectMapper();
        java.util.List<JsonNode> out = new java.util.ArrayList<JsonNode>();
        if (!Files.exists(file)) {
            return out;
        }
        for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            if (line.trim().isEmpty()) {
                continue;
            }
            out.add(m.readTree(line));
        }
        return out;
    }
}