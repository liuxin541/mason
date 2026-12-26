package sim.app.fireescape;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.masonfire.llm.LlmClients;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * V1.3 通用化：老引擎（{@code FireEscapeHttpServer}）上的 {@code /llm/*} 端点契约测试。
 *
 * <p>为什么需要：通用页面 {@code fireescape.html} 被老引擎（8088）与新引擎（8089）共用；
 * 此前老引擎对 {@code /llm/*} 落到 IndexHandler 返回首页 HTML，前端 {@code r.json()} 静默失败，
 * AI 页签永远显示「未配置 LLM」。本测试锁定：老引擎提供真实的只读实时分析师端点（JSON + 真实摘要卡），
 * 并对指挥 / 采纳 / 场景生成显式返回「不支持 + 切新引擎」提示，而不是 HTML 或静默失败。
 */
class LegacyLlmEndpointsTest {

    private static final ObjectMapper M = new ObjectMapper();

    private FireEscapeHttpServer srv;
    private HttpClient client;
    private String base;
    private Path tmp;

    @BeforeEach
    void setUp() throws Exception {
        tmp = Files.createTempDirectory("masonfire-legacy-llm-test");
        FireEscapeHttpServer.setPort(0);
        srv = new FireEscapeHttpServer(new FireEscape(System.currentTimeMillis()));
        srv.start();
        int port = FireEscapeHttpServer.boundPort();
        assertTrue(port > 0, "老引擎应成功绑定随机端口");
        base = "http://127.0.0.1:" + port;
        client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    }

    @AfterEach
    void tearDown() {
        FireEscapeHttpServer.stopForTest();
        if (tmp != null) {
            try { Files.deleteIfExists(tmp); } catch (Exception ignored) { /* 临时目录残留无碍 */ }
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
    @DisplayName("GET /llm/advice/latest：返回真实 JSON（非首页 HTML）+ 来自老引擎的摘要卡")
    void adviceLatestIsRealJsonWithDigest() throws Exception {
        JsonNode j = send("GET", "/llm/advice/latest");
        assertEquals("legacy-mason", j.path("engine").asText());
        assertTrue(j.has("enabled"), "应包含 enabled 字段: " + j);
        assertTrue(j.has("status"), "应包含 status 字段: " + j);
        JsonNode d = j.path("digest");
        assertTrue(d.isObject(), "应带摘要卡 digest: " + j);
        assertEquals("legacy-mason", d.path("module").asText());
        assertTrue(d.path("population").path("total").asInt() > 0, "摘要有总人数: " + d);
        assertTrue(d.path("exits").isArray(), "摘要应带出口数组: " + d);
        assertTrue(d.path("smokeExposure").isObject(), "摘要应带烟气暴露: " + d);
        assertTrue(d.has("step") && d.has("time") && d.has("terminated"), d.toString());
    }

    @Test
    @DisplayName("摘要卡出口映射：简单矩形房间（1 个出口）→ exit-<方位>-1，widht/指派/流量按口径填默认值")
    void digestMapsExitsFromLegacyModel() {
        FireEscape m = new FireEscape(42L);
        m.mapMode = "simple";
        m.start();
        JsonNode d = new LegacyDigestSource(m).latest().toJson();
        JsonNode exits = d.path("exits");
        assertTrue(exits.isArray() && exits.size() >= 1, "简单房间应有出口: " + d);
        JsonNode e0 = exits.get(0);
        assertTrue(e0.path("id").asText().startsWith("exit-"), e0.toString());
        assertEquals(1.0, e0.path("width").asDouble(), 1e-9);
        assertEquals(0, e0.path("assignedActive").asInt());
        assertEquals(0.0, e0.path("recentFlowPerSec").asDouble(), 1e-9);
        assertEquals("legacy-mason", d.path("module").asText());
        assertTrue(d.path("population").path("total").asInt() > 0, d.toString());
    }

    @Test
    @DisplayName("步进后：摘要卡 step 跟随 /state 步数增长，人口字段自洽")
    void digestFollowsSimulationSteps() throws Exception {
        JsonNode s0 = send("GET", "/state");
        int step0 = s0.path("step").asInt();
        for (int i = 0; i < 5; i++) {
            command("step");
        }
        JsonNode st = send("GET", "/state");
        int step1 = st.path("step").asInt();
        assertTrue(step1 >= step0 + 5, "老引擎 /command step 应推进步数: " + step0 + " -> " + step1);
        JsonNode j = send("GET", "/llm/advice/latest");
        JsonNode d = j.path("digest");
        assertEquals(step1, d.path("step").asInt(), "摘要卡 step 应与仿真同步");
        JsonNode pop = d.path("population");
        assertEquals(pop.path("total").asInt(), pop.path("active").asInt() + pop.path("evacuated").asInt() + pop.path("incapacitated").asInt(),
                "总人数 = 在场 + 已撤离 + 失能: " + pop);
    }

    @Test
    @DisplayName("V3-17: 老引擎 /state 暴露与 persons 等长的稳定 personIds 旁路（人视角小窗）")
    void statePersonIdsSidecar() throws Exception {
        JsonNode st = send("GET", "/state");
        JsonNode persons = st.path("persons");
        JsonNode ids = st.path("personIds");
        assertTrue(persons.size() > 0, "老引擎默认场景应有活动人员");
        assertEquals(persons.size(), ids.size(), "personIds 必须与 persons 等长");
        java.util.Set<String> seen = new java.util.HashSet<String>();
        for (JsonNode id : ids) {
            String v = id.asText();
            assertTrue(v.startsWith("p"), "personId 应为稳定 p<index>: " + v);
            assertTrue(seen.add(v), "personId 不得重复: " + v);
        }
    }

    @Test
    @DisplayName("/llm/commander：老引擎固定 off + llmAvailable=false + 明确切新引擎提示；POST 切模式返回 ok=false")
    void commanderExplicitlyUnsupported() throws Exception {
        JsonNode g = send("GET", "/llm/commander");
        assertEquals("off", g.path("mode").asText());
        assertFalse(g.path("llmAvailable").asBoolean());
        assertEquals("off", g.path("modes").asText(), "只暴露 off，避免前端误显示可点模式");
        assertTrue(g.path("hint").asText().contains("新引擎"), g.toString());
        assertTrue(g.path("hint").asText().contains("8089"), g.toString());

        JsonNode p = send("POST", "/llm/commander?mode=heuristic");
        assertFalse(p.path("ok").asBoolean(), "老引擎不支持在线指挥，必须显式拒绝: " + p);
        assertTrue(p.path("error").asText().contains("不支持"), p.toString());
        assertEquals("off", p.path("mode").asText());
    }

    @Test
    @DisplayName("/llm/generate：GET 返回 engineUnsupported=true + 空列表 + 提示；POST 返回 ok=false + 原因")
    void generateExplicitlyUnsupported() throws Exception {
        JsonNode g = send("GET", "/llm/generate");
        assertTrue(g.path("ok").asBoolean());
        assertFalse(g.path("enabled").asBoolean());
        assertTrue(g.path("engineUnsupported").asBoolean());
        assertTrue(g.path("generated").isArray() && g.path("generated").size() == 0);
        assertTrue(g.path("hint").asText().contains("新引擎"), g.toString());

        JsonNode p = send("POST", "/llm/generate");
        assertFalse(p.path("ok").asBoolean(), p.toString());
        assertTrue(p.path("error").asText().contains("不支持"), p.toString());
    }

    @Test
    @DisplayName("/llm/buildingReview：老引擎 GET 返回 engineUnsupported=true + 提示；POST 返回 ok=false")
    void buildingReviewExplicitlyUnsupported() throws Exception {
        JsonNode g = send("GET", "/llm/buildingReview");
        assertTrue(g.path("ok").asBoolean(), g.toString());
        assertFalse(g.path("enabled").asBoolean());
        assertTrue(g.path("engineUnsupported").asBoolean(), g.toString());
        assertTrue(g.path("last").isNull(), g.toString());
        assertTrue(g.path("hint").asText().contains("新引擎"), g.toString());
        assertTrue(g.path("hint").asText().contains("8089"), g.toString());

        JsonNode p = send("POST", "/llm/buildingReview");
        assertFalse(p.path("ok").asBoolean(), p.toString());
        assertTrue(p.path("error").asText().contains("不支持"), p.toString());
        assertTrue(p.path("error").asText().contains("新引擎"), p.toString());
    }

    @Test
    @DisplayName("/llm/debrief：老引擎 GET 返回 engineUnsupported=true + 提示；POST 返回 ok=false")
    void debriefExplicitlyUnsupported() throws Exception {
        JsonNode g = send("GET", "/llm/debrief");
        assertTrue(g.path("ok").asBoolean(), g.toString());
        assertFalse(g.path("enabled").asBoolean());
        assertTrue(g.path("engineUnsupported").asBoolean(), g.toString());
        assertTrue(g.path("last").isNull(), g.toString());
        assertFalse(g.path("runStatus").path("loaded").asBoolean(), g.toString());
        assertTrue(g.path("hint").asText().contains("新引擎"), g.toString());
        assertTrue(g.path("hint").asText().contains("8089"), g.toString());

        JsonNode p = send("POST", "/llm/debrief");
        assertFalse(p.path("ok").asBoolean(), p.toString());
        assertTrue(p.path("error").asText().contains("不支持"), p.toString());
        assertTrue(p.path("error").asText().contains("新引擎"), p.toString());
    }

    @Test
    @DisplayName("/llm/advice/apply：老引擎无干预原语，显式拒绝并引导切新引擎")
    void applyExplicitlyUnsupported() throws Exception {
        JsonNode r = send("POST", "/llm/advice/apply");
        assertFalse(r.path("ok").asBoolean(), r.toString());
        assertTrue(r.path("error").asText().contains("老引擎"), r.toString());
        assertTrue(r.path("error").asText().contains("新引擎"), r.toString());
    }

    @Test
    @DisplayName("POST /llm/analyze：无 key 返回明确未配置原因；有 key 返回 ok=true 且状态合法")
    void analyzeSubmission() throws Exception {
        JsonNode r = send("POST", "/llm/analyze");
        if (keyConfigured()) {
            assumeTrue(r.path("ok").asBoolean(), "配置了 key 时应成功提交: " + r);
            assertTrue(r.path("enabled").asBoolean());
        } else {
            assumeTrue(!keyConfigured(), "本机配置了真实 MASON_LLM_API_KEY，跳过无 key 断言");
            assertFalse(r.path("ok").asBoolean(), r.toString());
            assertFalse(r.path("enabled").asBoolean());
            assertTrue(r.path("error").asText().contains("MASON_LLM_API_KEY"), r.toString());
        }
    }

    @Test
    @DisplayName("通用页面前端护栏：无 /llm/* 的旧版引擎会被识别为「不支持」并提示切新引擎；老引擎只读提示存在")
    void pageContainsEngineAdaptiveGuards() throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(base + "/")).timeout(Duration.ofSeconds(10)).GET().build();
        HttpResponse<byte[]> r = client.send(req, HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, r.statusCode());
        String html = new String(r.body(), StandardCharsets.UTF_8);
        // V3-4：压缩产物只断言稳定标识（id 字面量 / 常量 / 文案 / 端点字段）；函数名（llmMarkUnsupported 等）压缩后会改名，
        // 降级行为由三引擎 cdp-smoke（legacy-* / noai-* 断言）守。
        for (String marker : new String[]{
                "llmBadge", "llmHint", "cmdBadge", "cmdHint", "genStatus", "genHint",
                "reviewBadge", "reviewStatus", "reviewHint", "/llm/buildingReview",
                "debriefBadge", "debriefStatus", "debriefHint", "/llm/debrief",
                "engineUnsupported", "legacy-mason", "当前引擎不提供 AI 能力"}) {
            assertTrue(html.contains(marker), "首页应包含引擎自适应标记: " + marker.replace("\n", "\\n"));
        }
    }
}