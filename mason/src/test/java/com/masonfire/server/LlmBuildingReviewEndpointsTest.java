package com.masonfire.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.masonfire.TestFixtures;
import com.masonfire.llm.LlmClients;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Comparator;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * V3-14：{@code /llm/buildingReview} HTTP 端点契约测试（真实 HttpServer，随机端口，不联网、不触发整楼仿真）。
 *
 * <p>覆盖：GET 能力与提示、POST 非法 base 被拒、无 key 时 POST 显式 disabled 且零调用、
 * 首页包含第四块「全楼同场 AI 诊断」面板标记。真实模型 POST 由真机验证与 cdp-smoke 守。
 */
class LlmBuildingReviewEndpointsTest {

    private static final ObjectMapper M = new ObjectMapper();

    private SimHttpServer srv;
    private HttpClient client;
    private String base;
    private Path tmp;

    @BeforeEach
    void setUp() throws Exception {
        tmp = Files.createTempDirectory("masonfire-llm-review-test");
        Files.createDirectories(tmp.resolve("scenarios"));
        srv = new SimHttpServer();
        srv.port = 0;
        srv.scenariosDir = tmp.resolve("scenarios");
        srv.outRoot = tmp.resolve("runs");
        srv.defaultConfig = TestFixtures.scenario("m1-smoke-basic.json");
        srv.start();
        base = "http://127.0.0.1:" + srv.actualPort();
        client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    }

    @AfterEach
    void tearDown() throws Exception {
        if (srv != null) srv.stop();
        if (tmp != null) {
            try (Stream<Path> w = Files.walk(tmp)) {
                w.sorted(Comparator.reverseOrder()).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (IOException ignored) { /* ignore */ }
                });
            } catch (IOException ignored) { /* ignore */ }
        }
    }

    private JsonNode send(String method, String path, String body) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(30));
        if (body == null) {
            b = b.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            b = b.method(method, HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
            b.header("Content-Type", "application/json");
        }
        HttpResponse<byte[]> r = client.send(b.build(), HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, r.statusCode(), method + " " + path);
        return M.readTree(new String(r.body(), StandardCharsets.UTF_8));
    }

    private boolean keyConfigured() {
        return LlmClients.fromEnv(tmp.resolve("probe-calls.jsonl")).available();
    }

    @Test
    @DisplayName("首页护栏：通用页面包含「全楼同场 AI 诊断」第四块面板（id / 按钮 / 摘要框 / 端点）")
    void pageContainsReviewPanel() throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(base + "/")).timeout(Duration.ofSeconds(10)).GET().build();
        HttpResponse<byte[]> r = client.send(req, HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, r.statusCode());
        String html = new String(r.body(), StandardCharsets.UTF_8);
        for (String marker : new String[]{
                "reviewBadge", "reviewBtn", "reviewStatus", "reviewHint", "reviewResult",
                "reviewDigestBox", "reviewDigestPre", "/llm/buildingReview"}) {
            assertTrue(html.contains(marker), "首页应包含全楼诊断面板标记: " + marker);
        }
    }

    @Test
    @DisplayName("GET /llm/buildingReview：能力与 key 一致，返回提示与 last=null（新引擎不标记 unsupported）")
    void getCapabilityShape() throws Exception {
        JsonNode j = send("GET", "/llm/buildingReview", null);
        assertTrue(j.path("ok").asBoolean(), j.toString());
        assertFalse(j.path("engineUnsupported").asBoolean(), j.toString());
        assertEquals("teaching-building", j.path("base").asText());
        assertEquals(keyConfigured(), j.path("enabled").asBoolean(), j.toString());
        assertTrue(j.has("hint") && !j.path("hint").asText().isEmpty(), j.toString());
        if (j.path("enabled").asBoolean()) {
            assertTrue(j.path("hint").asText().contains("112"), j.toString());
        } else {
            assertTrue(j.path("hint").asText().contains("未配置 LLM"), j.toString());
        }
        assertTrue(j.has("last"), j.toString());
        assertTrue(j.path("last").isNull(), "新启动服务尚无诊断结果: " + j);
    }

    @Test
    @DisplayName("POST 非法 base：直接拒绝且不触发整楼仿真/模型调用")
    void rejectsInvalidBase() throws Exception {
        JsonNode j = send("POST", "/llm/buildingReview", "{\"base\":\"../evil\"}");
        assertFalse(j.path("ok").asBoolean(), j.toString());
        assertFalse(j.path("enabled").asBoolean(), j.toString());
        assertTrue(j.path("error").asText().contains("invalid base"), j.toString());
    }

    @Test
    @DisplayName("GET 非法 base：同样拒绝")
    void rejectsInvalidBaseOnGet() throws Exception {
        JsonNode j = send("GET", "/llm/buildingReview?base=bad%20name", null);
        assertFalse(j.path("ok").asBoolean(), j.toString());
        assertTrue(j.path("error").asText().contains("invalid base"), j.toString());
    }

    @Test
    @DisplayName("未配置 key：POST 显式 disabled（LLM-001）且不跑整楼汇总")
    void postDisabledWithoutKey() throws Exception {
        assumeTrue(!keyConfigured(), "本机配置了真实 config/llm.properties key，跳过无 key 断言");
        JsonNode j = send("POST", "/llm/buildingReview", "{\"base\":\"teaching-building\"}");
        assertFalse(j.path("ok").asBoolean(), j.toString());
        assertFalse(j.path("enabled").asBoolean(), j.toString());
        assertEquals("disabled", j.path("status").asText());
        assertTrue(j.path("error").asText().contains("LLM-001"), j.toString());
        assertTrue(j.path("hint").asText().contains("未配置 LLM"), j.toString());
    }
}