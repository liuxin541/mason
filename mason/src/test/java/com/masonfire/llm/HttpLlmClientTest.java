package com.masonfire.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * V1.3 {@link HttpLlmClient} 的离线单测：用 JDK 自带 HttpServer 起本地桩服务，
 * 验证请求形状、响应解析与错误码映射——**不访问外网、不需要 API key**。
 */
class HttpLlmClientTest {

    private HttpServer server;

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
            server = null;
        }
    }

    private String start(HttpHandler handler) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", handler);
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
    }

    private static void respond(HttpExchange ex, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }

    @Test
    @DisplayName("成功：请求头带 Bearer、请求体形状正确、解析 choices[0].message.content 与 usage")
    void success() throws Exception {
        AtomicReference<String> auth = new AtomicReference<String>();
        AtomicReference<String> reqBody = new AtomicReference<String>();
        String base = start(ex -> {
            auth.set(ex.getRequestHeaders().getFirst("Authorization"));
            reqBody.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            respond(ex, 200, "{\"model\":\"Qwen/Qwen2.5-7B-Instruct\",\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"{\\\"ok\\\":true}\"}}],"
                    + "\"usage\":{\"prompt_tokens\":12,\"completion_tokens\":7}}");
        });
        LlmConfig cfg = new LlmConfig("test-key", base, "Qwen/Qwen2.5-7B-Instruct", 3000, 10);
        HttpLlmClient client = new HttpLlmClient(cfg);
        assertTrue(client.available());

        LlmReply reply = client.complete(LlmRequest.of("advice", 7, "sys", "user").withSampling(0.1, 64));

        assertEquals("Bearer test-key", auth.get());
        assertEquals("{\"ok\":true}", reply.content);
        assertEquals(12, reply.promptTokens);
        assertEquals(7, reply.completionTokens);
        JsonNode sent = new ObjectMapper().readTree(reqBody.get());
        assertEquals("Qwen/Qwen2.5-7B-Instruct", sent.path("model").asText());
        assertEquals(2, sent.path("messages").size());
        assertEquals("system", sent.path("messages").get(0).path("role").asText());
        assertEquals("user", sent.path("messages").get(1).path("content").asText());
        assertEquals(0.1, sent.path("temperature").asDouble(), 1e-9);
        assertEquals(64, sent.path("max_tokens").asInt());
        assertFalse(sent.path("stream").asBoolean(true));
    }

    @Test
    @DisplayName("HTTP 500 → LLM-002，错误消息含状态码、不含 API key")
    void httpError() throws Exception {
        String base = start(ex -> respond(ex, 500, "{\"message\":\"upstream exploded\"}"));
        HttpLlmClient client = new HttpLlmClient(new LlmConfig("secret-key-xyz", base, null, 3000, 10));
        LlmException e = assertThrows(LlmException.class, () -> client.complete(LlmRequest.of("advice", 1, "s", "u")));
        assertEquals("LLM-002", e.code());
        assertTrue(e.getMessage().contains("500"));
        assertFalse(e.getMessage().contains("secret-key-xyz"), "错误消息不得包含 API key");
    }

    @Test
    @DisplayName("响应缺 choices → LLM-003")
    void malformed() throws Exception {
        String base = start(ex -> respond(ex, 200, "{\"unexpected\":true}"));
        HttpLlmClient client = new HttpLlmClient(new LlmConfig("k", base, null, 3000, 10));
        LlmException e = assertThrows(LlmException.class, () -> client.complete(LlmRequest.of("advice", 1, "s", "u")));
        assertEquals("LLM-003", e.code());
    }

    @Test
    @DisplayName("超时 → LLM-004")
    void timeout() throws Exception {
        String base = start(ex -> {
            try {
                Thread.sleep(800);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            respond(ex, 200, "{}");
        });
        HttpLlmClient client = new HttpLlmClient(new LlmConfig("k", base, null, 150, 10));
        LlmException e = assertThrows(LlmException.class, () -> client.complete(LlmRequest.of("advice", 1, "s", "u")));
        assertEquals("LLM-004", e.code());
    }

    @Test
    @DisplayName("未配置 key → available=false，调用抛 LLM-001")
    void disabled() {
        HttpLlmClient client = new HttpLlmClient(new LlmConfig("", "http://127.0.0.1:1", null, 500, 10));
        assertFalse(client.available());
        LlmException e = assertThrows(LlmException.class, () -> client.complete(LlmRequest.of("advice", 1, "s", "u")));
        assertEquals("LLM-001", e.code());
    }

    @Test
    @DisplayName("配置：默认值、off 关闭、endpoint 去尾斜杠")
    void config() {
        LlmConfig def = LlmConfig.from(java.util.Collections.emptyMap());
        assertFalse(def.enabled());
        assertEquals(LlmConfig.DEFAULT_BASE_URL, def.baseUrl);
        assertEquals(LlmConfig.DEFAULT_MODEL, def.model);
        assertEquals(LlmConfig.DEFAULT_TIMEOUT_MS, def.timeoutMs);
        assertEquals("https://api.siliconflow.cn/v1/chat/completions", def.endpoint());

        java.util.Map<String, String> env = new java.util.HashMap<String, String>();
        env.put(LlmConfig.ENV_API_KEY, "off");
        assertFalse(LlmConfig.from(env).enabled());

        env.put(LlmConfig.ENV_API_KEY, "k");
        env.put(LlmConfig.ENV_BASE_URL, "http://x/v1/");
        env.put(LlmConfig.ENV_MODEL, " ");
        env.put(LlmConfig.ENV_TIMEOUT_MS, "abc");
        LlmConfig cfg = LlmConfig.from(env);
        assertTrue(cfg.enabled());
        assertEquals("http://x/v1/chat/completions", cfg.endpoint());
        assertEquals(LlmConfig.DEFAULT_MODEL, cfg.model);
        assertEquals(LlmConfig.DEFAULT_TIMEOUT_MS, cfg.timeoutMs);
        assertFalse(cfg.describe().contains("k="), "describe 不应泄漏 key");
    }
}