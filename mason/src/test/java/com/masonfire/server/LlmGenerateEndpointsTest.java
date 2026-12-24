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
 * V1.3 M5：{@code /llm/generate} HTTP 端点契约测试（真实 HttpServer，随机端口，scenariosDir 指向临时目录）。
 *
 * <p>覆盖：无 key 时 GET 明确 enabled=false + 配置提示、POST 被拒且不发起调用；已生成场景列表
 * （相对 scenariosDir 的 {@code generated/<file>} 路径可直接喂给 /loadScenario）；非法 JSON 请求体被拒。
 * 不依赖外网（无 key 断言在本机配了真实 key 时自动跳过）。
 */
class LlmGenerateEndpointsTest {

    private static final ObjectMapper M = new ObjectMapper();

    private SimHttpServer srv;
    private HttpClient client;
    private String base;
    private Path tmp;

    @BeforeEach
    void setUp() throws Exception {
        tmp = Files.createTempDirectory("masonfire-llm-generate-test");
        Files.createDirectories(tmp.resolve("scenarios"));
        srv = new SimHttpServer();
        srv.port = 0;
        // 生成产物落临时目录，不污染仓库 scenarios/m1
        srv.scenariosDir = tmp.resolve("scenarios");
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
    @DisplayName("M6 前端护栏：首页包含「AI 场景生成」面板（输入框 / 生成按钮 / 尝试历史 / 已生成列表 / 加载端点）")
    void pageContainsGeneratorPanel() throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(base + "/")).timeout(Duration.ofSeconds(10)).GET().build();
        HttpResponse<byte[]> r = client.send(req, HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, r.statusCode());
        String html = new String(r.body(), StandardCharsets.UTF_8);
        for (String marker : new String[]{
                "id=\"genReq\"", "id=\"genBtn\"", "id=\"genStatus\"", "id=\"genHistory\"", "id=\"genList\"",
                "gen-load-btn", "function runGenerate", "function genRenderHistory",
                "function genLoadScenario", "function genPollOnce", "genPollOnce();",
                "'/llm/generate'", "/loadScenario?name="}) {
            assertTrue(html.contains(marker), "首页应包含场景生成面板标记: " + marker);
        }
    }

    @Test
    @DisplayName("未配置 key：GET /llm/generate 返回 enabled=false + 配置提示 + 空列表")
    void getDisabledWithoutKey() throws Exception {
        assumeTrue(!keyConfigured(), "本机配置了真实 MASON_LLM_API_KEY，跳过无 key 断言");
        JsonNode j = send("GET", "/llm/generate", null);
        assertTrue(j.path("ok").asBoolean());
        assertFalse(j.path("enabled").asBoolean());
        assertTrue(j.path("hint").asText().contains("MASON_LLM_API_KEY"), j.toString());
        assertTrue(j.path("generated").isArray());
        assertEquals(0, j.path("generated").size());
    }

    @Test
    @DisplayName("未配置 key：POST /llm/generate 明确拒绝，attempts=0，不发起任何调用")
    void postDisabledWithoutKey() throws Exception {
        assumeTrue(!keyConfigured(), "本机配置了真实 MASON_LLM_API_KEY，跳过无 key 断言");
        JsonNode j = send("POST", "/llm/generate", "{\"requirement\":\"一个两层办公室，40 人，两个出口\"}");
        assertFalse(j.path("ok").asBoolean());
        assertFalse(j.path("enabled").asBoolean());
        assertEquals(0, j.path("attempts").asInt());
        assertTrue(j.path("error").asText().contains("MASON_LLM_API_KEY"), j.toString());
        assertTrue(j.path("history").isArray());
        assertEquals(0, j.path("history").size());
    }

    @Test
    @DisplayName("GET 列出已生成场景：file / scenarioId / name=generated/<file>（可直接传给 /loadScenario）")
    void listsGeneratedScenarios() throws Exception {
        Path genDir = tmp.resolve("scenarios").resolve("generated");
        Files.createDirectories(genDir);
        Files.write(genDir.resolve("generated-office-01.json"),
                "{\"scenarioId\":\"generated-office-01\"}".getBytes(StandardCharsets.UTF_8));
        JsonNode j = send("GET", "/llm/generate", null);
        JsonNode arr = j.path("generated");
        assertEquals(1, arr.size(), j.toString());
        assertEquals("generated-office-01.json", arr.get(0).path("file").asText());
        assertEquals("generated-office-01", arr.get(0).path("scenarioId").asText());
        assertEquals("generated/generated-office-01.json", arr.get(0).path("name").asText());
    }

    @Test
    @DisplayName("非法 JSON 请求体：拒绝并带「JSON 解析失败」")
    void rejectsMalformedBody() throws Exception {
        JsonNode j = send("POST", "/llm/generate", "not-json{");
        assertFalse(j.path("ok").asBoolean());
        assertTrue(j.path("error").asText().contains("JSON 解析失败"), j.toString());
    }
}