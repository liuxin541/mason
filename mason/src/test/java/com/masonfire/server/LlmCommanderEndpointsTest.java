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
 * V1.3 M4：{@code /llm/commander} HTTP 端点契约测试（真实 HttpServer，随机端口）。
 *
 * <p>覆盖：默认 off 不改变任何行为；合法/非法模式切换；未配置 key 时切 llm 被拒且保持原模式；
 * 服务端仿真加载后指挥员状态字段齐全。不依赖外网（无 key 断言在本机配了真实 key 时自动跳过）。
 */
class LlmCommanderEndpointsTest {

    private static final ObjectMapper M = new ObjectMapper();

    private SimHttpServer srv;
    private HttpClient client;
    private String base;
    private Path tmp;

    @BeforeEach
    void setUp() throws Exception {
        tmp = Files.createTempDirectory("masonfire-llm-commander-test");
        srv = new SimHttpServer();
        srv.port = 0;
        srv.scenariosDir = TestFixtures.scenario("m1-smoke-basic.json").getParent();
        srv.outRoot = tmp.resolve("runs");
        srv.defaultConfig = TestFixtures.scenario("m1-smoke-basic.json");
        srv.start();
        base = "http://127.0.0.1:" + srv.actualPort();
        client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    }

    @AfterEach
    void tearDown() throws Exception {
        if (srv != null) {
            srv.stop();
        }
        if (tmp != null) {
            try (Stream<Path> w = Files.walk(tmp)) {
                w.sorted(Comparator.reverseOrder()).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (IOException ignored) { /* temp 残留无碍 */ }
                });
            } catch (IOException ignored) { /* ignore */ }
        }
    }

    private JsonNode send(String method, String path) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(15))
                .method(method, HttpRequest.BodyPublishers.noBody()).build();
        HttpResponse<byte[]> r = client.send(req, HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, r.statusCode(), method + " " + path);
        return M.readTree(new String(r.body(), StandardCharsets.UTF_8));
    }

    private void command(String cmd) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(base + "/command"))
                .timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("cmd=" + cmd, StandardCharsets.UTF_8))
                .build();
        assertEquals(200, client.send(req, HttpResponse.BodyHandlers.discarding()).statusCode());
    }

    private boolean keyConfigured() {
        return LlmClients.fromEnv(tmp.resolve("probe-calls.jsonl")).available();
    }

    @Test
    @DisplayName("默认 off：GET /llm/commander 返回 mode=off、可用模式说明与完整状态字段")
    void defaultOff() throws Exception {
        JsonNode j = send("GET", "/llm/commander");
        assertEquals("off", j.path("mode").asText());
        assertEquals("off|heuristic|llm", j.path("modes").asText());
        assertEquals(0, j.path("decisions").asInt());
        assertEquals(0, j.path("actionsApplied").asInt());
        assertEquals(0, j.path("actionsFailed").asInt());
        assertEquals(0, j.path("callsUsed").asInt());
        assertTrue(j.has("everySteps"));
        assertTrue(j.has("maxCalls"));
        assertTrue(j.has("inFlight"));
        assumeTrue(!keyConfigured(), "本机配置了真实 MASON_LLM_API_KEY，跳过无 key 断言");
        assertFalse(j.path("llmAvailable").asBoolean());
        assertTrue(j.path("hint").asText().contains("MASON_LLM_API_KEY"), j.toString());
    }

    @Test
    @DisplayName("模式切换：非法模式被拒且保持原模式；heuristic 可切；步进后状态仍可读；可切回 off")
    void switchModes() throws Exception {
        JsonNode bad = send("POST", "/llm/commander?mode=bogus");
        assertFalse(bad.path("ok").asBoolean());
        assertTrue(bad.path("error").asText().contains("未知指挥模式"), bad.toString());
        assertEquals("off", bad.path("mode").asText());

        JsonNode h = send("POST", "/llm/commander?mode=heuristic");
        assertTrue(h.path("ok").asBoolean(), h.toString());
        assertEquals("heuristic", h.path("mode").asText());

        for (int i = 0; i < 12; i++) {
            command("step");
        }
        JsonNode after = send("GET", "/llm/commander");
        assertEquals("heuristic", after.path("mode").asText());
        assertTrue(after.path("actionsApplied").asInt() >= 0);
        assertEquals(0, after.path("callsUsed").asInt(), "规则臂不调用模型");

        JsonNode off = send("POST", "/llm/commander?mode=off");
        assertTrue(off.path("ok").asBoolean(), off.toString());
        assertEquals("off", off.path("mode").asText());
    }

    @Test
    @DisplayName("M4 前端护栏：首页包含指挥员面板（模式按钮 / 状态区 / 轮询 / 切换端点）")
    void pageContainsCommanderPanel() throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(base + "/")).timeout(Duration.ofSeconds(10)).GET().build();
        HttpResponse<byte[]> r = client.send(req, HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, r.statusCode());
        String html = new String(r.body(), StandardCharsets.UTF_8);
        for (String marker : new String[]{
                "id=\"cmdBadge\"", "id=\"cmdHint\"", "id=\"cmdStatus\"", "class=\"cmd-mode-btn\"",
                "data-mode=\"heuristic\"", "data-mode=\"llm\"", "/llm/commander?mode=",
                "function cmdRender", "function pollCommander", "pollCommander();"}) {
            assertTrue(html.contains(marker), "首页应包含指挥员面板标记: " + marker);
        }
    }

    @Test
    @DisplayName("未配置 key：切 llm 被拒（ok=false + 提示 MASON_LLM_API_KEY），模式保持 off")
    void llmModeRejectedWithoutKey() throws Exception {
        assumeTrue(!keyConfigured(), "本机配置了真实 MASON_LLM_API_KEY，跳过无 key 断言");
        JsonNode r = send("POST", "/llm/commander?mode=llm");
        assertFalse(r.path("ok").asBoolean());
        assertTrue(r.path("error").asText().contains("MASON_LLM_API_KEY"), r.toString());
        assertEquals("off", r.path("mode").asText());
    }
}