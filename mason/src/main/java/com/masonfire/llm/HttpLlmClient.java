package com.masonfire.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * OpenAI 兼容的 {@code /chat/completions} 客户端（V1.3）。
 *
 * <p>只用 JDK 8 自带的 {@link HttpURLConnection} + 既有的 Jackson，**不新增 Maven 依赖**
 * （保持 {@code mvn -o} 离线构建；主代码编译口径是 {@code --release 8}，所以不能用
 * Java 11+ 的 {@code java.net.http.HttpClient} / {@code InputStream.readAllBytes()}）。
 *
 * <p>默认模型选非思考型小模型（{@code Qwen/Qwen2.5-7B-Instruct}）：低时延、JSON 输出稳定；
 * 若换成带思考的模型，{@code reasoning_content} 会被忽略、只取 {@code content}。
 *
 * <p>安全：API key 只出现在请求头，不出现在任何异常消息/日志中；HTTP 错误体截断到 300 字符。
 */
public final class HttpLlmClient implements LlmClient {

    private static final int ERROR_BODY_LIMIT = 300;

    private final LlmConfig cfg;
    private final ObjectMapper mapper = new ObjectMapper();

    public HttpLlmClient(LlmConfig cfg) {
        this.cfg = cfg;
    }

    @Override
    public boolean available() {
        return cfg.enabled();
    }

    @Override
    public String describe() {
        return "http(" + cfg.model + ")";
    }

    @Override
    public LlmReply complete(LlmRequest req) throws LlmException {
        if (!cfg.enabled()) {
            throw new LlmException("LLM-001", "LLM 未配置或已关闭（在 config/llm.properties 写 apiKey，或设置 " + LlmConfig.ENV_API_KEY + "）");
        }
        String body;
        try {
            body = buildBody(req);
        } catch (IOException e) {
            throw new LlmException("LLM-003", "请求体序列化失败: " + e.getMessage(), e);
        }
        long t0 = System.nanoTime();
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(cfg.endpoint()).openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(Math.min(cfg.timeoutMs, 5000));
            conn.setReadTimeout(cfg.timeoutMs);
            conn.setDoOutput(true);
            conn.setRequestProperty("Authorization", "Bearer " + cfg.apiKey);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            conn.setRequestProperty("Accept", "application/json");
            byte[] payload = body.getBytes(StandardCharsets.UTF_8);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(payload);
            }
            int status = conn.getResponseCode();
            InputStream in = status / 100 == 2 ? conn.getInputStream() : conn.getErrorStream();
            String respBody = in == null ? "" : readAll(in);
            long ms = (System.nanoTime() - t0) / 1_000_000L;
            if (status / 100 != 2) {
                throw new LlmException("LLM-002", "HTTP " + status + ": " + abbreviate(respBody));
            }
            return parse(respBody, ms);
        } catch (SocketTimeoutException e) {
            throw new LlmException("LLM-004", "调用超时（" + cfg.timeoutMs + "ms）", e);
        } catch (IOException e) {
            throw new LlmException("LLM-002", "网络错误: " + e.getClass().getSimpleName() + " " + e.getMessage(), e);
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    private String buildBody(LlmRequest req) throws IOException {
        ObjectNode root = mapper.createObjectNode();
        root.put("model", cfg.model);
        ArrayNode msgs = root.putArray("messages");
        if (req.system != null && !req.system.isEmpty()) {
            ObjectNode s = msgs.addObject();
            s.put("role", "system");
            s.put("content", req.system);
        }
        ObjectNode u = msgs.addObject();
        u.put("role", "user");
        u.put("content", req.user);
        root.put("temperature", req.temperature);
        root.put("max_tokens", req.maxTokens);
        root.put("stream", false);
        return mapper.writeValueAsString(root);
    }

    private LlmReply parse(String responseBody, long latencyMs) throws LlmException {
        JsonNode root;
        try {
            root = mapper.readTree(responseBody);
        } catch (IOException e) {
            throw new LlmException("LLM-003", "响应不是合法 JSON: " + abbreviate(responseBody), e);
        }
        JsonNode choices = root.path("choices");
        if (!choices.isArray() || choices.size() == 0) {
            throw new LlmException("LLM-003", "响应缺少 choices: " + abbreviate(responseBody));
        }
        JsonNode message = choices.get(0).path("message");
        JsonNode contentNode = message.path("content");
        if (contentNode.isMissingNode() || contentNode.isNull()) {
            throw new LlmException("LLM-003", "响应缺少 message.content: " + abbreviate(responseBody));
        }
        String model = root.path("model").asText(cfg.model);
        JsonNode usage = root.path("usage");
        int promptTokens = usage.path("prompt_tokens").asInt(-1);
        int completionTokens = usage.path("completion_tokens").asInt(-1);
        return new LlmReply(contentNode.asText(""), model, latencyMs, promptTokens, completionTokens);
    }

    private static String readAll(InputStream in) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) >= 0) {
            bos.write(buf, 0, n);
        }
        return new String(bos.toByteArray(), StandardCharsets.UTF_8);
    }

    private static String abbreviate(String s) {
        if (s == null) {
            return "";
        }
        String oneLine = s.replaceAll("\\s+", " ").trim();
        return oneLine.length() <= ERROR_BODY_LIMIT ? oneLine : oneLine.substring(0, ERROR_BODY_LIMIT) + "…";
    }
}