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
 * V3-15：{@code /llm/debrief} HTTP 端点契约测试（真实 HttpServer，随机端口，不联网、不触发真实模型）。
 *
 * <p>覆盖：首页第五块「仿真复盘报告」面板标记、GET 能力/运行状态、未加载场景时 POST 被拒（有 key 也不调用模型）、
 * 无 key 时 POST 显式 disabled（LLM-001）。真实模型复盘由真机验证守。
 */
class LlmDebriefEndpointsTest {

    private static final ObjectMapper M = new ObjectMapper();

    private SimHttpServer srv;
    private HttpClient client;
    private String base;
    private Path tmp;

    @BeforeEach
    void setUp() throws Exception {
        tmp = Files.createTempDirectory("masonfire-llm-debrief-test");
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
    @DisplayName("首页护栏：通用页面包含「仿真复盘报告」第五块面板（id / 按钮 / 摘要框 / 端点）")
    void pageContainsDebriefPanel() throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(base + "/")).timeout(Duration.ofSeconds(10)).GET().build();
        HttpResponse<byte[]> r = client.send(req, HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, r.statusCode());
        String html = new String(r.body(), StandardCharsets.UTF_8);
        for (String marker : new String[]{
                "debriefBadge", "debriefBtn", "debriefStatus", "debriefHint", "debriefResult",
                "debriefDigestBox", "debriefDigestPre", "/llm/debrief"}) {
            assertTrue(html.contains(marker), "首页应包含复盘报告面板标记: " + marker);
        }
    }

    @Test
    @DisplayName("GET /llm/debrief：能力与 key 一致，返回场景/运行状态与 last=null（新引擎不标 unsupported）")
    void getCapabilityShape() throws Exception {
        JsonNode j = send("GET", "/llm/debrief", null);
        assertTrue(j.path("ok").asBoolean(), j.toString());
        assertFalse(j.path("engineUnsupported").asBoolean(), j.toString());
        assertEquals(keyConfigured(), j.path("enabled").asBoolean(), j.toString());
        assertFalse(j.path("scenarioId").asText().isEmpty(), j.toString());
        JsonNode rs = j.path("runStatus");
        assertTrue(rs.path("loaded").asBoolean(), j.toString());
        assertFalse(rs.path("finalized").asBoolean(), j.toString());
        assertFalse(rs.path("terminated").asBoolean(), j.toString());
        assertTrue(j.has("hint") && !j.path("hint").asText().isEmpty(), j.toString());
        if (j.path("enabled").asBoolean()) {
            assertTrue(j.path("hint").asText().contains("复盘"), j.toString());
        } else {
            assertTrue(j.path("hint").asText().contains("未配置 LLM"), j.toString());
        }
        assertTrue(j.has("last"), j.toString());
        assertTrue(j.path("last").isNull(), "新启动服务尚无复盘结果: " + j);
    }

    @Test
    @DisplayName("POST /llm/debrief：未加载场景时被拒（有 key 也不调用模型）")
    void postWithoutScenarioRejected() throws Exception {
        SimHttpServer bare = new SimHttpServer();
        bare.port = 0;
        bare.scenariosDir = tmp.resolve("scenarios");
        bare.outRoot = tmp.resolve("runs2");
        bare.defaultConfig = null;
        bare.start();
        try {
            String b2 = "http://127.0.0.1:" + bare.actualPort();
            HttpRequest req = HttpRequest.newBuilder(URI.create(b2 + "/llm/debrief"))
                    .timeout(Duration.ofSeconds(30))
                    .POST(HttpRequest.BodyPublishers.ofString("{}", StandardCharsets.UTF_8))
                    .header("Content-Type", "application/json").build();
            HttpResponse<byte[]> r = client.send(req, HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(200, r.statusCode());
            JsonNode j = M.readTree(new String(r.body(), StandardCharsets.UTF_8));
            assertFalse(j.path("ok").asBoolean(), j.toString());
            if (keyConfigured()) {
                assertEquals("no-scenario", j.path("status").asText(), j.toString());
                assertTrue(j.path("error").asText().contains("尚未加载场景"), j.toString());
                assertEquals(0, j.path("attempts").asInt(), j.toString());
            } else {
                assertEquals("disabled", j.path("status").asText(), j.toString());
                assertTrue(j.path("error").asText().contains("LLM-001"), j.toString());
                assertEquals(0, j.path("attempts").asInt(), j.toString());
            }
            // GET 也应显示未加载
            HttpRequest gReq = HttpRequest.newBuilder(URI.create(b2 + "/llm/debrief"))
                    .timeout(Duration.ofSeconds(10)).GET().build();
            JsonNode g = M.readTree(new String(client.send(gReq, HttpResponse.BodyHandlers.ofByteArray()).body(),
                    StandardCharsets.UTF_8));
            assertFalse(g.path("runStatus").path("loaded").asBoolean(), g.toString());
        } finally {
            bare.stop();
        }
    }

    @Test
    @DisplayName("未配置 key：POST 显式 disabled（LLM-001），不进入复盘流程")
    void postDisabledWithoutKey() throws Exception {
        assumeTrue(!keyConfigured(), "本机配置了真实 config/llm.properties key，跳过无 key 断言");
        JsonNode j = send("POST", "/llm/debrief", "{}");
        assertFalse(j.path("ok").asBoolean(), j.toString());
        assertFalse(j.path("enabled").asBoolean(), j.toString());
        assertEquals("disabled", j.path("status").asText());
        assertTrue(j.path("error").asText().contains("LLM-001"), j.toString());
        assertTrue(j.path("hint").asText().contains("未配置 LLM"), j.toString());
    }
}