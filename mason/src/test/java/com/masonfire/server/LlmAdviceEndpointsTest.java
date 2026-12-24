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
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * V1.3 M2：LLM 实时分析师三个 HTTP 端点的端到端契约测试（真实 HttpServer，随机端口）。
 *
 * <p>覆盖：未配置 key 时的 disabled 降级、步进后摘要卡可见、采纳建议经既有干预通道生效并留痕、
 * 非法动作/非法出口/非法 JSON 的拒绝路径。不依赖外网（disabled 用例在检测到本机配置了真实 key 时自动跳过）。
 */
class LlmAdviceEndpointsTest {

    private static final ObjectMapper M = new ObjectMapper();

    private SimHttpServer srv;
    private HttpClient client;
    private String base;
    private Path tmp;

    @BeforeEach
    void setUp() throws Exception {
        tmp = Files.createTempDirectory("masonfire-llm-advice-test");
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

    // ===== HTTP 辅助 =====

    private JsonNode send(String method, String path, String body) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(15));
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

    private JsonNode get(String path) throws Exception {
        return send("GET", path, null);
    }

    private JsonNode post(String path, String body) throws Exception {
        return send("POST", path, body);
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

    private Path findFile(String name) throws IOException {
        try (Stream<Path> w = Files.walk(tmp)) {
            return w.filter(p -> p.getFileName().toString().equals(name)).findFirst().orElse(null);
        }
    }

    // ===== 用例 =====

    @Test
    @DisplayName("M3 前端护栏：首页包含 AI 分析侧栏与三端点调用（页签/按钮/采纳/轮询）")
    void pageContainsAiPanel() throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(base + "/")).timeout(Duration.ofSeconds(10)).GET().build();
        HttpResponse<byte[]> r = client.send(req, HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, r.statusCode());
        String html = new String(r.body(), StandardCharsets.UTF_8);
        // V3-4：正式页为 Vue 3 + Vite 压缩产物 —— 只断言「产物稳定标识」：元素 id 字面量、页签 key、端点路径、提示文案；
        // 函数名（llmApplySuggestion / pollLlmAdvice 等）压缩后会改名，运行行为由 cdp-smoke 的 ai* 断言守。
        for (String marker : new String[]{
                "rpPageAi", "llmAnalyzeBtn", "llmSuggestions",
                "llmDigestPre", "/llm/advice/latest", "/llm/analyze",
                "/llm/advice/apply", "data-rp"}) {
            assertTrue(html.contains(marker), "首页应包含 AI 分析侧栏标记: " + marker);
        }
    }

    @Test
    @DisplayName("未配置 key：/llm/advice/latest 返回 enabled=false,status=disabled")
    void latestDisabledWhenNoKey() throws Exception {
        assumeTrue(!keyConfigured(), "本机配置了真实 MASON_LLM_API_KEY，跳过 disabled 断言");
        JsonNode j = get("/llm/advice/latest");
        assertFalse(j.path("enabled").asBoolean());
        assertEquals("disabled", j.path("status").asText());
    }

    @Test
    @DisplayName("未配置 key：/llm/analyze 明确拒绝且不发起任何调用")
    void analyzeDisabledWhenNoKey() throws Exception {
        assumeTrue(!keyConfigured(), "本机配置了真实 MASON_LLM_API_KEY，跳过 disabled 断言");
        JsonNode j = post("/llm/analyze", "");
        assertFalse(j.path("ok").asBoolean());
        assertFalse(j.path("enabled").asBoolean());
        assertEquals("disabled", j.path("status").asText());
        assertTrue(j.path("error").asText().contains("MASON_LLM_API_KEY"), j.toString());
    }

    @Test
    @DisplayName("步进后：/llm/advice/latest 附带与 /state 同步的局面摘要卡")
    void digestVisibleAfterSteps() throws Exception {
        for (int i = 0; i < 6; i++) {
            command("step");
        }
        JsonNode j = get("/llm/advice/latest");
        assertTrue(j.has("digest"), "应附带 digest 摘要卡");
        JsonNode d = j.path("digest");
        assertEquals(20, d.path("population").path("total").asInt(), d.toString());
        // 摘要卡步号与 /state 一致（采样是每 5 步一张，6 步内必有一张落在当前或上一步）
        int stateStep = get("/state").path("step").asInt();
        int digestStep = d.path("step").asInt();
        assertTrue(digestStep <= stateStep && stateStep - digestStep < 5,
                "digest.step=" + digestStep + " state.step=" + stateStep);
    }

    @Test
    @DisplayName("采纳 guidance：经既有干预通道生效，并落 llm-applied.jsonl 与 interventions.jsonl")
    void applyGuidanceTakesEffectAndIsRecorded() throws Exception {
        JsonNode r = post("/llm/advice/apply", "{\"action\":\"guidance\",\"params\":{\"exitId\":\"exit-north\"}}");
        assertTrue(r.path("ok").asBoolean(), r.toString());
        Path applied = findFile("llm-applied.jsonl");
        assertNotNull(applied, "应写出 llm-applied.jsonl");
        List<String> lines = Files.readAllLines(applied, StandardCharsets.UTF_8);
        assertEquals(1, lines.size());
        JsonNode rec = M.readTree(lines.get(0));
        assertEquals("guidance", rec.path("action").asText());
        assertTrue(rec.path("ok").asBoolean());
        assertNotNull(findFile("interventions.jsonl"), "应经既有通道写入 interventions.jsonl");
        // 被采纳的出口指引对后续状态可见
        JsonNode st = get("/state");
        assertTrue(st.toString().contains("exit-north"), "state 应体现已采纳的指引");
    }

    @Test
    @DisplayName("采纳 hold 与 clearHold：参数夹紧后经 HoldSpec 校验通过")
    void applyHoldAndClearHold() throws Exception {
        JsonNode h = post("/llm/advice/apply",
                "{\"action\":\"hold\",\"params\":{\"steps\":12,\"scope\":\"all\",\"period\":12,\"stagger\":1}}");
        assertTrue(h.path("ok").asBoolean(), h.toString());
        JsonNode c = post("/llm/advice/apply", "{\"action\":\"clearHold\",\"params\":{}}");
        assertTrue(c.path("ok").asBoolean(), c.toString());
    }

    @Test
    @DisplayName("非法出口 / 未知动作 / 非法 JSON 一律拒绝且不落状态")
    void rejectsInvalidRequests() throws Exception {
        JsonNode badExit = post("/llm/advice/apply",
                "{\"action\":\"guidance\",\"params\":{\"exitId\":\"no-such-exit\"}}");
        assertFalse(badExit.path("ok").asBoolean());
        assertTrue(badExit.path("error").asText().startsWith("CFG-001"), badExit.toString());

        JsonNode badAction = post("/llm/advice/apply", "{\"action\":\"reconfigure\",\"params\":{}}");
        assertFalse(badAction.path("ok").asBoolean());
        assertTrue(badAction.path("error").asText().startsWith("CFG-001"), badAction.toString());

        JsonNode badJson = post("/llm/advice/apply", "not-json{");
        assertFalse(badJson.path("ok").asBoolean());
        assertTrue(badJson.path("error").asText().contains("JSON 解析失败"), badJson.toString());

        // 被拒绝的请求也要留痕（ok=false），便于复盘；非法 JSON 在解析阶段即被拒、没有 action 可记，不落痕
        Path applied = findFile("llm-applied.jsonl");
        assertNotNull(applied);
        assertEquals(2, Files.readAllLines(applied, StandardCharsets.UTF_8).size());
        for (String line : Files.readAllLines(applied, StandardCharsets.UTF_8)) {
            assertFalse(M.readTree(line).path("ok").asBoolean(), line);
        }
    }
}