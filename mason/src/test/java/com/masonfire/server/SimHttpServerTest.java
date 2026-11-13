package com.masonfire.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.masonfire.TestFixtures;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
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
import java.util.zip.GZIPInputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M1 Web 服务端到端契约测试：真实启动 JDK HttpServer（随机端口），用 HttpClient 打全部端点。
 *
 * <p>验证两类契约：① 与原 fireescape.html 兼容的 /state 数据形状；② 控制/场景/降级端点行为。
 * 这些测试同时为 680 行的 SimHttpServer 提供覆盖率，避免门禁余量被未测代码吃掉。
 */
class SimHttpServerTest {

    private static final ObjectMapper M = new ObjectMapper();

    private SimHttpServer srv;
    private HttpClient client;
    private String base;
    private Path tmp;

    @BeforeEach
    void setUp() throws Exception {
        tmp = Files.createTempDirectory("masonfire-web-test");
        srv = new SimHttpServer();
        srv.port = 0;                       // 由系统分配空闲端口，避免并行/残留冲突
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

    private HttpResponse<byte[]> request(String method, String path, String body, boolean gzip)
            throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path))
                .timeout(Duration.ofSeconds(15))
                .header("Accept-Encoding", gzip ? "gzip" : "identity");
        if (body == null) {
            b = b.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            b = b.method(method, HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
            b.header("Content-Type", "application/x-www-form-urlencoded");
        }
        return client.send(b.build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private byte[] bodyOf(HttpResponse<byte[]> r) throws IOException {
        byte[] bytes = r.body();
        if ("gzip".equalsIgnoreCase(r.headers().firstValue("Content-Encoding").orElse(""))) {
            try (GZIPInputStream gz = new GZIPInputStream(new ByteArrayInputStream(bytes))) {
                return gz.readAllBytes();
            }
        }
        return bytes;
    }

    private String text(String path) throws Exception {
        HttpResponse<byte[]> r = request("GET", path, null, false);
        assertEquals(200, r.statusCode(), "GET " + path);
        return new String(bodyOf(r), StandardCharsets.UTF_8);
    }

    private JsonNode json(String path) throws Exception {
        return M.readTree(text(path));
    }

    private JsonNode jsonGzip(String path) throws Exception {
        HttpResponse<byte[]> r = request("GET", path, null, true);
        assertEquals(200, r.statusCode(), "GET(gzip) " + path);
        return M.readTree(new String(bodyOf(r), StandardCharsets.UTF_8));
    }

    private int command(String cmd) throws Exception {
        return request("POST", "/command", "cmd=" + cmd, false).statusCode();
    }

    private JsonNode state() throws Exception {
        return json("/state");
    }

    private void waitForStep(int minStep) throws Exception {
        for (int i = 0; i < 40; i++) {
            if (state().path("step").asInt() >= minStep) {
                return;
            }
            Thread.sleep(50);
        }
        assertTrue(false, "自动步进 2s 内未推进到 step>=" + minStep);
    }

    // ===== ① 前端资源与 /state 兼容契约 =====

    @Test
    @DisplayName("AC-M1-01: / 返回原 fireescape.html（自包含，无需改前端）")
    void indexServesLegacyHtml() throws Exception {
        String html = text("/");
        assertTrue(html.length() > 100_000, "前端资源应完整（>=100KB），实际 " + html.length());
        assertTrue(html.contains("/state"), "前端应轮询 /state");
    }

    @Test
    @DisplayName("AC-M1-02: /state 形状与原 3D 体素契约兼容（depth=1, 数组 [z][x][y]）")
    void stateMatchesLegacyContract() throws Exception {
        JsonNode s = state();
        assertEquals(1, s.path("depth").asInt());
        assertEquals(1, s.path("stride").asInt());
        int w = s.path("width").asInt();
        int h = s.path("height").asInt();
        assertTrue(w > 0 && h > 0, "网格尺寸有效");
        for (String f : new String[]{"fire", "smoke", "obstacle", "inside"}) {
            JsonNode arr = s.path(f);
            assertEquals(1, arr.size(), f + " 应为单层 [z][x][y]");
            assertEquals(w, arr.get(0).size(), f + " 的 x 维");
            assertEquals(h, arr.get(0).get(0).size(), f + " 的 y 维");
        }
        assertEquals(1, s.path("obstacle").get(0).get(0).get(0).asInt(), "外墙应为障碍");
        assertEquals(293.2, s.path("fire").get(0).get(0).get(0).asDouble(), 0.11,
                "火强度映射为温度尺度（初值≈T_AMBIENT）");
        assertTrue(s.path("exits").size() > 0, "出口非空");
        assertTrue(s.path("total").asInt() > 0, "初始人员非空");
        assertTrue(s.path("persons").size() > 0, "persons 数组非空");
        assertTrue(s.path("persons").get(0).size() == 3, "person 为 [x,y,0]");
        assertEquals(0, s.path("floorSlabs").get(0).asInt());
        assertTrue(s.has("running") && s.has("finalized"), "运行标志存在");
        assertTrue(s.has("voxelSize") && s.has("originOffset"), "体素元信息存在");
    }

    @Test
    @DisplayName("AC-M1-02b: 未加载场景时 buildState 返回安全的空契约")
    void emptyControllerState() {
        SimHttpServer idle = new SimHttpServer();
        JsonNode s = M.valueToTree(idle.controller.buildState());
        assertEquals(0, s.path("width").asInt());
        assertEquals(1, s.path("depth").asInt());
        assertEquals(0, s.path("fire").size());
        assertFalse(s.path("running").asBoolean());
        assertFalse(s.path("finalized").asBoolean());
    }

    @Test
    @DisplayName("AC-M1-02c: /state 支持 gzip（大响应压缩路径）")
    void stateSupportsGzip() throws Exception {
        HttpResponse<byte[]> r = request("GET", "/state", null, true);
        assertEquals("gzip", r.headers().firstValue("Content-Encoding").orElse(""),
                "大响应应启用 gzip");
        assertTrue(jsonGzip("/state").has("step"));
    }

    // ===== ② 步进与运行控制 =====

    @Test
    @DisplayName("AC-M1-03: cmd=step 精确推进单步，时间同步递增")
    void stepAdvancesState() throws Exception {
        assertEquals(0, state().path("step").asInt());
        double t0 = state().path("currentTime").asDouble();
        // ctx.step 是 0-based 步序号（stepOnce(step) 内赋值，与 CLI 输出契约一致）：
        // 第 N 次单步执行的是第 N-1 步，故 /state.step 依次为 0,1,2。
        for (int i = 1; i <= 3; i++) {
            assertEquals(200, command("step"));
            assertEquals(i - 1, state().path("step").asInt());
        }
        assertTrue(state().path("currentTime").asDouble() > t0, "仿真时间应推进");
    }

    @Test
    @DisplayName("AC-M1-04: start/pause/speed_N/resume 控制自动步进")
    void autoSteppingControls() throws Exception {
        assertEquals(200, command("speed_2"));
        assertEquals(200, command("start"));
        waitForStep(2);
        assertTrue(state().path("running").asBoolean(), "start 后 running=true");

        assertEquals(200, command("pause"));
        assertFalse(state().path("running").asBoolean(), "pause 后 running=false");

        assertEquals(200, command("resume"));
        int before = state().path("step").asInt();
        for (int i = 0; i < 40 && state().path("step").asInt() <= before; i++) {
            Thread.sleep(50);
        }
        assertTrue(state().path("step").asInt() > before, "resume 后继续推进");
        assertEquals(200, command("pause"));
    }

    @Test
    @DisplayName("AC-M1-05: reset 归零并重载当前场景")
    void resetReturnsToZero() throws Exception {
        for (int i = 0; i < 5; i++) {
            command("step");
        }
        assertTrue(state().path("step").asInt() > 0);
        assertEquals(200, command("reset"));
        assertEquals(0, state().path("step").asInt());
        assertTrue(state().path("total").asInt() > 0, "复位后人员重新生成");
    }

    @Test
    @DisplayName("AC-M1-06: togglePersons 仅显隐人员，不改变计数")
    void togglePersons() throws Exception {
        int total = state().path("total").asInt();
        assertTrue(state().path("persons").size() > 0);
        command("togglePersons");
        assertEquals(0, state().path("persons").size());
        assertEquals(total, state().path("total").asInt());
        command("togglePersons");
        assertTrue(state().path("persons").size() > 0);
    }

    @Test
    @DisplayName("AC-M1-07: noFire 剥离全部火源，火温保持环境温度")
    void noFireStripsSources() throws Exception {
        assertTrue(state().path("fireSourceCount").asInt() > 0);
        command("noFire");
        JsonNode s = state();
        assertEquals(0, s.path("fireSourceCount").asInt());
        JsonNode fire = s.path("fire").get(0);
        for (JsonNode row : fire) {
            for (JsonNode v : row) {
                assertEquals(293.2, v.asDouble(), 0.11, "无火模式全场应为环境温度");
            }
        }
    }

    // ===== ③ 场景管理与旧端点复用 =====

    @Test
    @DisplayName("AC-M1-08: /scenarios 列出 M1 场景，/loadScenario 成功与失败分支")
    void scenariosAndLoadScenario() throws Exception {
        JsonNode list = json("/scenarios").path("scenarios");
        assertTrue(list.size() >= 5, "M1 场景数 >=5，实际 " + list.size());
        boolean found = false;
        for (JsonNode n : list) {
            if ("m1-rescue.json".equals(n.path("id").asText())) {
                found = true;
            }
        }
        assertTrue(found, "应列出 m1-rescue.json");

        JsonNode ok = M.readTree(text("/loadScenario?name=m1-rescue.json"));
        assertTrue(ok.path("ok").asBoolean(), "已存在场景应加载成功");
        assertEquals("m1-rescue.json", ok.path("scenario").asText());
        command("pause");

        JsonNode missing = M.readTree(text("/loadScenario?name=not-exist.json"));
        assertFalse(missing.path("ok").asBoolean());
        assertTrue(missing.path("error").asText().contains("not found"));
    }

    @Test
    @DisplayName("AC-M1-09: /listMaps + /loadMap 复用为场景切换（旧前端零改动可用）")
    void legacyMapEndpointsReused() throws Exception {
        JsonNode maps = json("/listMaps").path("maps");
        assertTrue(maps.size() >= 5, "地图列表应返回 M1 场景文件名");
        assertTrue(maps.toString().contains("m1-rescue.json"));
        assertEquals(200, request("POST", "/loadMap?name=m1-no-fire.json", null, false).statusCode());
        command("pause");
        assertTrue(state().path("width").asInt() > 0, "加载后状态仍有效");
        assertEquals(200, request("POST", "/loadMap?name=missing.json", null, false).statusCode(),
                "缺失地图不得返回 404（旧前端不解析响应体）");
    }

    @Test
    @DisplayName("AC-M1-10: 在线画图端点优雅降级为只读（200 + ok:false，不 404）")
    void readOnlyEditorsDegrade() throws Exception {
        for (String p : new String[]{"/setBoundary", "/setFireSources", "/saveMap", "/uploadMapImage"}) {
            HttpResponse<byte[]> r = request("POST", p, "{}", false);
            assertEquals(200, r.statusCode(), p + " 不应 404");
            JsonNode j = M.readTree(bodyOf(r));
            assertFalse(j.path("ok").asBoolean(), p);
            assertTrue(j.path("message").asText().contains("场景"), p + " 应给出可操作提示");
        }
    }

    @Test
    @DisplayName("AC-M1-11: /smokeVolume 与语义信息桩契约")
    void volumeAndSemanticStubs() throws Exception {
        JsonNode s1 = json("/smokeVolume?stride=1");
        int w = s1.path("width").asInt(), h = s1.path("height").asInt();
        assertEquals(1, s1.path("depth").asInt());
        assertEquals(1, s1.path("stride").asInt());
        assertEquals(w * h, s1.path("smoke").size());
        assertEquals(w * h, s1.path("temp").size());

        JsonNode s2 = json("/smokeVolume?stride=2");
        assertEquals(2, s2.path("stride").asInt());
        assertEquals(((w + 1) / 2) * ((h + 1) / 2), s2.path("smoke").size());

        JsonNode sem = json("/ifc_output/semantic_info.json");
        assertEquals(0, sem.path("floorSlabs").get(0).asInt());
        assertEquals(6, sem.path("buildingBboxWorld").size());
    }

    // ===== ④ 显式落盘（save） =====

    @Test
    @DisplayName("AC-M1-12: cmd=save 写出 output.json 且前端仍保留终态画面")
    void saveWritesOutputAndKeepsFinalFrame() throws Exception {
        for (int i = 0; i < 5; i++) {
            command("step");
        }
        int totalBefore = state().path("total").asInt();
        assertEquals(200, command("save"));

        boolean found;
        try (Stream<Path> w = Files.walk(srv.outRoot)) {
            found = w.anyMatch(p -> p.getFileName().toString().equals("output.json"));
        }
        assertTrue(found, "save 应产出 output.json 归档");

        JsonNode s = state();
        assertTrue(s.path("finalized").asBoolean(), "save 后标记 finalized");
        assertEquals(totalBefore, s.path("total").asInt(), "终态快照应保留人员数（不被模块关闭清空）");
        assertFalse(s.path("running").asBoolean());

        // save 后仍可 start：自动重载场景重播
        assertEquals(200, command("start"));
        assertFalse(state().path("finalized").asBoolean(), "重播后 finalized 复位");
        command("pause");
    }

    @Test
    @DisplayName("AC-M1-13: 未知命令与非法速度不得破坏服务")
    void unknownCommandsAreHarmless() throws Exception {
        assertEquals(200, command("not_a_command"));
        assertEquals(200, command("speed_abc"));
        assertEquals(200, command("speed_999"));
        assertEquals(0, state().path("step").asInt());
        assertNotNull(srv.controller);
    }
}
