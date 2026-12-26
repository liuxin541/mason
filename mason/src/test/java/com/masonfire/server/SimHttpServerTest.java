package com.masonfire.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.masonfire.TestFixtures;
import com.masonfire.util.TextFiles;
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
        // 生效来源必须是 classpath 那份：多副本时代「改了 resources 页面但浏览器没变」的回归护栏
        assertTrue(html.contains("compareMatrix"), "应为 classpath 当前版本（含 /compareMatrix 面板），而非历史副本");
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
    @DisplayName("AC-M1-12: /modules 列出智能体模块，/loadScenario 可按模块加载变体")
    void modulesEndpointAndVariantLoad() throws Exception {
        JsonNode mods = json("/modules");
        String all = mods.path("modules").toString();
        assertTrue(all.contains("\"default\""), "应列出 default: " + all);
        assertTrue(all.contains("\"coordinated\""), "应列出 coordinated: " + all);

        JsonNode ok = M.readTree(text("/loadScenario?name=m1-no-fire.json&module=coordinated"));
        assertTrue(ok.path("ok").asBoolean(), "按模块加载应成功: " + ok);
        assertEquals("coordinated", ok.path("module").asText());
        command("pause");

        JsonNode after = json("/modules");
        assertEquals("coordinated", after.path("current").asText(), "当前模块应切换为 coordinated");
    }

    @Test
    @DisplayName("AC-M1-13: /compare 同场景跑 default 与 coordinated 两个模块并返回指标")
    void compareEndpointRunsBothModules() throws Exception {
        JsonNode r = M.readTree(text("/compare?name=m1-no-fire.json&exitFlow=false"));
        assertTrue(r.path("ok").asBoolean(), "对比应成功: " + r);
        JsonNode rows = r.path("rows");
        assertEquals(2, rows.size(), "应返回两行");
        assertEquals("default", rows.get(0).path("module").asText());
        assertEquals("coordinated", rows.get(1).path("module").asText());
        for (JsonNode row : rows) {
            assertTrue(row.has("status") && row.has("evacuated") && row.has("rerouteAvg"),
                    "每行应有 status/evacuated/rerouteAvg: " + row);
        }
    }

    @Test
    @DisplayName("AC-M1-14: /compareMatrix 异步任务提交、轮询到 done 并给出聚合")
    void compareMatrixJobCompletes() throws Exception {
        JsonNode sub = M.readTree(text("/compareMatrix?name=m1-no-fire.json&seeds=1,7&exitFlow=false"));
        assertTrue(sub.path("ok").asBoolean(), "提交应成功: " + sub);
        String jobId = sub.path("jobId").asText();
        assertTrue(jobId.startsWith("job-"), "应返回 jobId: " + jobId);
        assertEquals(4, sub.path("total").asInt(), "2 模块 × 2 种子 = 4");

        JsonNode done = null;
        for (int i = 0; i < 60; i++) {
            JsonNode s = json("/compareMatrix?jobId=" + jobId);
            if ("done".equals(s.path("state").asText()) || "failed".equals(s.path("state").asText())) {
                done = s;
                break;
            }
            Thread.sleep(500);
        }
        assertNotNull(done, "任务应在超时前结束");
        assertEquals("done", done.path("state").asText(), "任务应成功: " + done);
        assertEquals(4, done.path("rows").size());
        assertEquals(4, done.path("progress").asInt());
        assertTrue(done.path("summary").has("coordinated"), "应给出按模块聚合: " + done.path("summary"));
    }

    @Test
    @DisplayName("AC-M1-16: 矩阵任务落盘 job.json，进程重启后可读回；running 恢复为 interrupted 并可续跑")
    void compareMatrixJobSurvivesRestart() throws Exception {
        JsonNode sub = M.readTree(text("/compareMatrix?name=m1-no-fire.json&seeds=1,2&exitFlow=false"));
        String jobId = sub.path("jobId").asText();
        JsonNode done = waitMatrix(jobId, 120);
        assertEquals("done", done.path("state").asText(), done.toString());
        assertEquals(4, done.path("rows").size());

        Path jobJson = tmp.resolve("runs").resolve("_matrix").resolve(jobId).resolve("job.json");
        assertTrue(Files.isRegularFile(jobJson), "任务必须落盘: " + jobJson);
        JsonNode persisted = M.readTree(TextFiles.read(jobJson, StandardCharsets.UTF_8));
        assertEquals("done", persisted.path("state").asText());
        assertEquals(4, persisted.path("rows").size());
        assertEquals("m1-no-fire.json", persisted.path("scenario").asText());

        // 换一个服务实例（同一 outRoot）模拟进程重启：任务表应被扫描恢复
        srv.stop();

        // 再手写一份"崩溃时正在跑"的 job.json（state=running，2 行已完成），验证重启改判 interrupted
        String crashedId = "job-crashed-1";
        Path crashedDir = tmp.resolve("runs").resolve("_matrix").resolve(crashedId);
        Files.createDirectories(crashedDir);
        TextFiles.write(crashedDir.resolve("job.json"), "{\"jobId\":\"" + crashedId + "\","
                + "\"scenario\":\"m1-no-fire.json\",\"exitFlow\":false,\"seeds\":[1,2],"
                + "\"state\":\"running\",\"progress\":2,\"total\":4,\"rows\":[],\"summary\":{}}",
                StandardCharsets.UTF_8);
        SimHttpServer restarted = new SimHttpServer();
        restarted.port = 0;
        restarted.scenariosDir = TestFixtures.scenario("m1-smoke-basic.json").getParent();
        restarted.outRoot = tmp.resolve("runs");
        restarted.defaultConfig = TestFixtures.scenario("m1-smoke-basic.json");
        restarted.start();
        try {
            String base2 = "http://127.0.0.1:" + restarted.actualPort();
            HttpResponse<byte[]> resp = client.send(HttpRequest.newBuilder(
                            URI.create(base2 + "/compareMatrix?jobId=" + jobId))
                    .timeout(Duration.ofSeconds(10)).GET().build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            JsonNode restored = M.readTree(new String(resp.body(), StandardCharsets.UTF_8));
            assertTrue(restored.path("ok").asBoolean(), "重启后应能读到历史任务: " + restored);
            assertEquals("done", restored.path("state").asText());
            assertEquals(4, restored.path("rows").size(), "逐行结果也应恢复");

            // 崩溃残留：running 必须改判 interrupted，既不自动续跑、也不谎报完成
            JsonNode crashed = M.readTree(new String(client.send(HttpRequest.newBuilder(
                            URI.create(base2 + "/compareMatrix?jobId=" + crashedId))
                    .timeout(Duration.ofSeconds(10)).GET().build(),
                    HttpResponse.BodyHandlers.ofByteArray()).body(), StandardCharsets.UTF_8));
            assertEquals("interrupted", crashed.path("state").asText(), "running 应改判 interrupted: " + crashed);
            assertEquals(2, crashed.path("progress").asInt());
            String onDisk = TextFiles.read(crashedDir.resolve("job.json"), StandardCharsets.UTF_8);
            assertTrue(onDisk.contains("interrupted"), "改判结果必须回写磁盘: " + onDisk);
        } finally {
            restarted.stop();
            // 交回给 tearDown 的 srv 一个已停止实例，避免重复 stop 报错
            srv = restarted;
        }
    }

    @Test
    @DisplayName("AC-M1-17: 取消停在当前进度，续跑跳过已完成组合直至 total")
    void compareMatrixCancelThenResume() throws Exception {
        JsonNode sub = M.readTree(text("/compareMatrix?name=m1-no-fire.json&seeds=1,2,3&exitFlow=false"));
        String jobId = sub.path("jobId").asText();
        assertEquals(6, sub.path("total").asInt());

        JsonNode cancel = M.readTree(text("/cancelMatrix?jobId=" + jobId));
        assertTrue(cancel.path("ok").asBoolean() || "job already finished".equals(cancel.path("error").asText()),
                cancel.toString());
        JsonNode stopped = waitMatrix(jobId, 60);
        assertEquals("cancelled", stopped.path("state").asText(), "应停在 cancelled: " + stopped);
        int doneRows = stopped.path("rows").size();
        assertTrue(doneRows < 6, "取消后不应跑满: " + doneRows);

        JsonNode again = M.readTree(text("/cancelMatrix?jobId=" + jobId));
        assertFalse(again.path("ok").asBoolean(), "已结束的任务不可重复取消");

        JsonNode resume = M.readTree(text("/compareMatrix?jobId=" + jobId + "&resume=1"));
        assertTrue(resume.path("ok").asBoolean(), resume.toString());
        assertTrue(resume.path("resumed").asBoolean(), "resume=1 必须被识别为续跑: " + resume);
        JsonNode finished = waitMatrix(jobId, 180);
        assertEquals("done", finished.path("state").asText(), finished.toString());
        assertEquals(6, finished.path("rows").size(), "续跑必须补齐且不重复");
        assertEquals(6, finished.path("progress").asInt());
    }

    /** 轮询到终态（done/failed/cancelled/interrupted），返回最后一次响应。 */
    private JsonNode waitMatrix(String jobId, int maxPolls) throws Exception {
        JsonNode last = null;
        for (int i = 0; i < maxPolls; i++) {
            last = json("/compareMatrix?jobId=" + jobId);
            String st = last.path("state").asText();
            if ("done".equals(st) || "failed".equals(st) || "cancelled".equals(st) || "interrupted".equals(st)) {
                return last;
            }
            Thread.sleep(250);
        }
        assertNotNull(last, "轮询应有响应");
        return last;
    }

    @Test
    @DisplayName("AC-M1-19: 停服时正在跑的矩阵落成 interrupted 且 worker 不再后台续跑，重启可续")
    void stopInterruptsRunningMatrix() throws Exception {
        JsonNode sub = M.readTree(text("/compareMatrix?name=m1-coordinated.json&seeds=1,2,3&exitFlow=true"));
        String jobId = sub.path("jobId").asText();
        assertEquals(6, sub.path("total").asInt());
        for (int i = 0; i < 80; i++) {              // 等到"跑了一部分但没跑完"
            JsonNode s = json("/compareMatrix?jobId=" + jobId);
            if (s.path("progress").asInt() >= 1 && s.path("progress").asInt() < 6) {
                break;
            }
            if ("done".equals(s.path("state").asText())) {
                break;                              // 跑太快也不阻塞，下面用落盘状态判断
            }
            Thread.sleep(200);
        }

        srv.stop();                                  // 停机：必须把任务收成可续状态并让 worker 停下

        Path jobJson = tmp.resolve("runs").resolve("_matrix").resolve(jobId).resolve("job.json");
        JsonNode saved = M.readTree(TextFiles.read(jobJson, StandardCharsets.UTF_8));
        String st = saved.path("state").asText();
        assertTrue("interrupted".equals(st) || "done".equals(st), "停机后不应停在 running: " + saved);
        int progress = saved.path("progress").asInt();
        Thread.sleep(1500);
        JsonNode later = M.readTree(TextFiles.read(jobJson, StandardCharsets.UTF_8));
        assertEquals(progress, later.path("progress").asInt(), "停机后 worker 不得继续跑（进度不许再涨）");
        assertEquals(st, later.path("state").asText());

        // 重启同 outRoot：任务可被续跑到 total
        SimHttpServer restarted = new SimHttpServer();
        restarted.port = 0;
        restarted.scenariosDir = TestFixtures.scenario("m1-smoke-basic.json").getParent();
        restarted.outRoot = tmp.resolve("runs");
        restarted.defaultConfig = TestFixtures.scenario("m1-smoke-basic.json");
        restarted.start();
        srv = restarted;
        try {
            if (!"done".equals(st)) {
                String base2 = "http://127.0.0.1:" + restarted.actualPort();
                HttpResponse<byte[]> rs = client.send(HttpRequest.newBuilder(
                                URI.create(base2 + "/compareMatrix?jobId=" + jobId + "&resume=1"))
                        .timeout(Duration.ofSeconds(20)).GET().build(),
                        HttpResponse.BodyHandlers.ofByteArray());
                assertTrue(new String(rs.body(), StandardCharsets.UTF_8).contains("\"resumed\":true"),
                        "停机留下的任务必须可续跑");
                JsonNode finished = null;
                for (int i = 0; i < 400; i++) {
                    HttpResponse<byte[]> st2 = client.send(HttpRequest.newBuilder(
                                    URI.create(base2 + "/compareMatrix?jobId=" + jobId))
                            .timeout(Duration.ofSeconds(10)).GET().build(),
                            HttpResponse.BodyHandlers.ofByteArray());
                    finished = M.readTree(new String(st2.body(), StandardCharsets.UTF_8));
                    if ("done".equals(finished.path("state").asText())) {
                        break;
                    }
                    Thread.sleep(250);
                }
                assertNotNull(finished);
                assertEquals("done", finished.path("state").asText(), finished.toString());
                assertEquals(6, finished.path("rows").size(), "续跑补齐且不重复");
            }
        } finally {
            if (srv != null && srv != restarted) {
                srv = restarted;
            }
        }
    }

    @Test
    @DisplayName("AC-M1-18: 协同参数在加载期生效，/components 暴露参数与知识传播统计")
    void coordinatedParamsApplyOnLoad() throws Exception {
        String d0 = System.getProperty("mason.coordinated.discoverCells");
        String s0 = System.getProperty("mason.coordinated.shareRadius");
        String t0 = System.getProperty("mason.coordinated.trustMargin");
        try {
            JsonNode load = M.readTree(text(
                    "/loadScenario?name=m1-coordinated-open.json&module=coordinated"
                            + "&coordDiscover=8&coordShare=3&coordTrust=0.25"));
            assertTrue(load.path("ok").asBoolean(), load.toString());

            JsonNode info = json("/components").path("current").path("moduleInfo");
            assertEquals("coordinated", json("/components").path("current").path("agents").asText());
            assertEquals(8, info.path("discoverCells").asInt(), "加载期参数必须生效: " + info);
            assertEquals(3, info.path("shareRadius").asInt());
            assertEquals(0.25, info.path("trustMargin").asDouble(), 1e-9);
            assertTrue(info.has("known"), "应给出知识传播统计");

            // 越界参数必须拒绝且不写半套配置
            JsonNode bad = M.readTree(text("/loadScenario?name=m1-no-fire.json&coordDiscover=999"));
            assertFalse(bad.path("ok").asBoolean(), bad.toString());
            assertTrue(bad.path("error").asText().contains("coordDiscover"));

            // 换回 default：不再有协同参数（但策略零件自述仍在）
            JsonNode back = M.readTree(text("/loadScenario?name=m1-no-fire.json&module=default"));
            assertTrue(back.path("ok").asBoolean(), back.toString());
            JsonNode dInfo = json("/components").path("current").path("moduleInfo");
            assertFalse(dInfo.has("trustMargin"), "default 模块不该有协同参数");
        } finally {
            restoreProp("mason.coordinated.discoverCells", d0);
            restoreProp("mason.coordinated.shareRadius", s0);
            restoreProp("mason.coordinated.trustMargin", t0);
        }
    }

    private static void restoreProp(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }

    @Test
    @DisplayName("AC-M1-50: /hold 停令下发、范围校验、清除，且默认不改任何轨迹")
    void holdEndpoint() throws Exception {
        JsonNode off = M.readTree(text("/hold?steps=0"));
        assertTrue(off.path("ok").asBoolean(), off.toString());
        assertEquals(0, off.path("orderHoldSteps").asInt(), "steps=0 等价于清除停令");

        JsonNode all = M.readTree(text("/hold?steps=15&scope=all"));
        assertTrue(all.path("ok").asBoolean(), all.toString());
        assertEquals(15, all.path("orderHoldSteps").asInt());
        assertEquals(0, all.path("orderHoldScope").asInt());
        assertTrue(all.path("step").asInt() >= 0);

        JsonNode odd = M.readTree(text("/hold?steps=20&scope=odd"));
        assertTrue(odd.path("ok").asBoolean(), odd.toString());
        assertEquals(1, odd.path("orderHoldScope").asInt(), "odd 编码为 1；只停一半人是「人为错峰」而非「削弱指令」");

        JsonNode even = M.readTree(text("/hold?steps=20&scope=even"));
        assertTrue(even.path("ok").asBoolean(), even.toString());
        assertEquals(2, even.path("orderHoldScope").asInt(), "even 编码为 2，且必须与 odd 可区分");

        JsonNode dirty = M.readTree(text("/hold?steps=20&scope=smoky"));
        assertTrue(dirty.path("ok").asBoolean(), dirty.toString());
        assertEquals(3, dirty.path("orderHoldScope").asInt(), "smoky=停浓的一半（按中位数分割）");

        JsonNode clean = M.readTree(text("/hold?steps=20&scope=clean"));
        assertTrue(clean.path("ok").asBoolean(), clean.toString());
        assertEquals(4, clean.path("orderHoldScope").asInt(), "clean=停淡的一半");

        JsonNode queue = M.readTree(text("/hold?steps=20&scope=queue"));
        assertTrue(queue.path("ok").asBoolean(), queue.toString());
        assertEquals(5, queue.path("orderHoldScope").asInt(), "queue=只停正在排队的人");

        JsonNode flow = M.readTree(text("/hold?steps=20&scope=flow"));
        assertTrue(flow.path("ok").asBoolean(), flow.toString());
        assertEquals(6, flow.path("orderHoldScope").asInt(), "flow=只停正在通行的人（计量放行）");

        JsonNode badScope = M.readTree(text("/hold?steps=15&scope=half"));
        assertFalse(badScope.path("ok").asBoolean());
        assertTrue(badScope.path("error").asText().contains("scope"), badScope.toString());

        JsonNode badSteps = M.readTree(text("/hold?steps=201"));
        assertFalse(badSteps.path("ok").asBoolean(), "上限 200：停令是「暂避」不是「停摆」");
        assertTrue(badSteps.path("error").asText().contains("steps"), badSteps.toString());

        JsonNode badNum = M.readTree(text("/hold?steps=abc"));
        assertFalse(badNum.path("ok").asBoolean());

        // 占空比：每 period 步停 steps 步，循环。省略 period 必须退回一次性停令。
        JsonNode duty = M.readTree(text("/hold?steps=5&scope=all&period=20"));
        assertTrue(duty.path("ok").asBoolean(), duty.toString());
        assertEquals(5, duty.path("orderHoldSteps").asInt());
        assertEquals(20, duty.path("orderHoldPeriod").asInt(), "占空比要能回显，否则实验分不清「常驻」和「错峰」");

        JsonNode once = M.readTree(text("/hold?steps=15&scope=all"));
        assertTrue(once.path("ok").asBoolean(), once.toString());
        assertEquals(0, once.path("orderHoldPeriod").asInt(), "不带 period 时必须回到 §50 的一次性停令");

        JsonNode badDuty = M.readTree(text("/hold?steps=25&period=20"));
        assertFalse(badDuty.path("ok").asBoolean(), "steps 大于 period 等于全员常驻停，必须拒绝");
        assertTrue(badDuty.path("error").asText().contains("period"), badDuty.toString());

        JsonNode badPeriod = M.readTree(text("/hold?steps=5&period=201"));
        assertFalse(badPeriod.path("ok").asBoolean());

        JsonNode stagger = M.readTree(text("/hold?steps=5&period=20&stagger=1"));
        assertTrue(stagger.path("ok").asBoolean(), stagger.toString());
        assertEquals(1, stagger.path("orderHoldStagger").asInt(), "错相是占空比之外的第二自由度");

        JsonNode badStagger = M.readTree(text("/hold?steps=5&stagger=1"));
        assertFalse(badStagger.path("ok").asBoolean(), "没有 period 时相位毫无意义，必须拒绝");
        assertTrue(badStagger.path("error").asText().contains("stagger"), badStagger.toString());

        JsonNode cleared = M.readTree(text("/hold?steps=0"));
        assertTrue(cleared.path("ok").asBoolean(), cleared.toString());
        assertEquals(0, cleared.path("orderHoldSteps").asInt(), "清除后停令步数归零");
    }

    @DisplayName("AC-M1-20c: /guidance 下发与撤销、/state 回显、干预写盘，且 default 模块不消费")
    void guidanceEndpoint() throws Exception {
        JsonNode on = M.readTree(text("/guidance?exitId=exit-north"));
        assertTrue(on.path("ok").asBoolean(), on.toString());
        assertEquals("exit-north", on.path("exitId").asText());
        assertFalse(on.path("consumedByModule").asBoolean(), "默认模块不消费指挥信息");
        JsonNode gd = state().path("guidance");
        assertEquals("exit-north", gd.path("exitId").asText(), "/state 必须回显当前指引");
        assertTrue(gd.path("step").asInt() >= 0);
        assertFalse(gd.path("consumedByModule").asBoolean());

        JsonNode bad = M.readTree(text("/guidance?exitId=no-such-exit"));
        assertFalse(bad.path("ok").asBoolean());
        assertTrue(bad.path("error").asText().contains("未知出口"), bad.toString());

        JsonNode off = M.readTree(text("/guidance?exitId=clear"));
        assertTrue(off.path("ok").asBoolean(), off.toString());
        assertTrue(state().path("guidance").path("exitId").isNull(), "撤销后不应残留出口");

        // 协同模块：同一入口必须被标记为「消费」
        JsonNode load = M.readTree(text("/loadScenario?name=m1-coordinated-open.json"));
        assertTrue(load.path("ok").asBoolean(), load.toString());
        JsonNode on2 = M.readTree(text("/guidance?exitId=exit-east"));
        assertTrue(on2.path("ok").asBoolean(), on2.toString());
        assertTrue(on2.path("consumedByModule").asBoolean(), "协同模块应消费指挥信息");

        // 干预记录落盘（JSON Lines）：每次加载场景一个 runDir，所以要跨目录汇总
        java.util.List<Path> logs = new java.util.ArrayList<Path>();
        try (java.util.stream.Stream<Path> w = Files.walk(tmp.resolve("runs"))) {
            w.filter(p -> p.getFileName().toString().equals("interventions.jsonl")).forEach(logs::add);
        }
        assertFalse(logs.isEmpty(), "必须落盘 interventions.jsonl");
        StringBuilder lines = new StringBuilder();
        for (Path p : logs) {
            lines.append(TextFiles.read(p, StandardCharsets.UTF_8));
        }
        assertTrue(lines.toString().contains("\"type\":\"guidance_set\""), "应有下发记录: " + lines);
        assertTrue(lines.toString().contains("\"type\":\"guidance_clear\""), "应有撤销记录: " + lines);
        assertTrue(lines.toString().contains("\"applied\":false"), "default 模块的记录应标 applied=false");
    }

    @Test
    @DisplayName("AC-27-03: 干预时刻可从 interventions.jsonl 回读，且与响应、/state 回显同源")
    void interventionStepReadback() throws Exception {
        JsonNode hold = M.readTree(text("/hold?steps=5&scope=all"));
        assertTrue(hold.path("ok").asBoolean(), hold.toString());
        int holdStep = hold.path("step").asInt();

        JsonNode gd = M.readTree(text("/guidance?exitId=exit-north"));
        assertTrue(gd.path("ok").asBoolean(), gd.toString());
        int gdStep = gd.path("step").asInt();

        // 界面竖线画在 /state 回显的 step 上，必须与下发响应同源，否则曲线与记录差一帧
        JsonNode gi = state().path("guidance");
        assertEquals(gdStep, gi.path("step").asInt(), "回显时刻必须等于下发时刻");
        assertEquals("exit-north", gi.path("exitId").asText());

        // 盘上回读：每个 loadScenario 一个 runDir，要跨目录汇总
        java.util.List<Path> logs = new java.util.ArrayList<Path>();
        try (java.util.stream.Stream<Path> w = Files.walk(tmp.resolve("runs"))) {
            w.filter(p -> p.getFileName().toString().equals("interventions.jsonl")).forEach(logs::add);
        }
        assertFalse(logs.isEmpty(), "必须落盘 interventions.jsonl");

        int holdSeen = -1, gdSeen = -1;
        for (Path p : logs) {
            for (String line : TextFiles.read(p, StandardCharsets.UTF_8).split("\n")) {
                if (line.trim().isEmpty()) {
                    continue;
                }
                JsonNode o = M.readTree(line);
                assertTrue(o.path("step").asInt() >= 0, "每条干预都要带时刻: " + line);
                assertTrue(o.path("time").isNumber(), "每条干预都要带仿真时刻: " + line);
                assertTrue(o.has("applied"), "要记下这条指令是否真被执行: " + line);
                assertTrue(o.has("module"), "要看得出是哪个模块在消费: " + line);
                if ("hold_order".equals(o.path("type").asText())) {
                    holdSeen = o.path("step").asInt();
                }
                if ("guidance_set".equals(o.path("type").asText())) {
                    gdSeen = o.path("step").asInt();
                }
            }
        }
        assertEquals(holdStep, holdSeen, "停令的落盘时刻必须等于响应里的 step");
        assertEquals(gdStep, gdSeen, "广播的落盘时刻必须等于响应里的 step");
    }

    @Test
    @DisplayName("AC-M1-47: /guidance 支持分流指令，非法组合被拒且不污染当前指引")
    void guidanceSplitEndpoint() throws Exception {
        JsonNode split = M.readTree(text("/guidance?exitId=exit-north&exitId2=exit-south&quota=0.5"));
        assertTrue(split.path("ok").asBoolean(), split.toString());
        assertEquals("exit-north", split.path("exitId").asText());
        assertEquals("exit-south", split.path("exitId2").asText());
        assertEquals(0.5, split.path("quota").asDouble(), 1e-9);

        // 分流出口与主出口相同 = 没有分流，必须拒绝而不是静默退化
        JsonNode same = M.readTree(text("/guidance?exitId=exit-north&exitId2=exit-north&quota=0.5"));
        assertFalse(same.path("ok").asBoolean());
        assertTrue(same.path("error").asText().contains("相同"), same.toString());

        // 越界 quota 同样拒绝；两种失败都不能改掉已经生效的指引
        JsonNode over = M.readTree(text("/guidance?exitId=exit-south&exitId2=exit-north&quota=1.5"));
        assertFalse(over.path("ok").asBoolean());
        assertEquals("exit-north", state().path("guidance").path("exitId").asText(),
                "被拒的指令不应改写当前指引");

        JsonNode badId = M.readTree(text("/guidance?exitId=exit-north&exitId2=no-such&quota=0.5"));
        assertFalse(badId.path("ok").asBoolean());
        assertTrue(badId.path("error").asText().contains("未知分流出口"), badId.toString());

        // 单出口指令必须把分流的残留清干净，否则撤销后仍会按旧 quota 分配
        assertTrue(M.readTree(text("/guidance?exitId=exit-south")).path("ok").asBoolean());
        assertFalse(state().path("guidance").has("exitId2"), "单出口指令不应残留分流字段");
    }

    @Test
    @DisplayName("AC-M1-47b: 分流按序号散列分配，比例单调且与序号顺序无关")
    void guidanceQuotaScatter() {
        // 同一序号永远得到同一个值：分流结果必须可复现
        for (int i = 0; i < 50; i++) {
            assertEquals(com.masonfire.agent.CoordinatedAgentModule.scatter01(i),
                    com.masonfire.agent.CoordinatedAgentModule.scatter01(i), 0.0);
        }
        // 值域 [0,1)
        int n = 2000;
        int below = 0;
        for (int i = 0; i < n; i++) {
            double v = com.masonfire.agent.CoordinatedAgentModule.scatter01(i);
            assertTrue(v >= 0.0 && v < 1.0, "散列值必须落在 [0,1)：" + v);
            if (v < 0.5) below++;
        }
        // 近似均匀：一半左右落在 0.5 以下，误差不超过 5%
        assertTrue(Math.abs(below - n / 2) < n / 20, "0.5 以下的占比应接近一半，实际 " + below + "/" + n);
        // 与序号顺序无关：前 10 个不能全是同一侧（否则等于「只通知前 N 个人」）
        int first10 = 0;
        for (int i = 0; i < 10; i++) {
            if (com.masonfire.agent.CoordinatedAgentModule.scatter01(i) < 0.5) first10++;
        }
        assertTrue(first10 > 0 && first10 < 10, "前 10 个必须两侧都有，实际 " + first10);
    }

    @Test
    @DisplayName("AC-M1-21: /blockExit 封堵出口——出口集合收缩、重复/未知 id 被拒、引导随之失效、写干预记录")
    void blockExitEndpoint() throws Exception {
        JsonNode load = M.readTree(text("/loadScenario?name=m1-coordinated-open.json"));
        assertTrue(load.path("ok").asBoolean(), load.toString());
        int cellsBefore = json("/state").path("exits").size();
        assertTrue(cellsBefore >= 6, "三个出口各 2 cell，实际 " + cellsBefore);

        // 先指着 exit-west 广播，再把它堵上：指引必须自动撤销，否则把人往墙里赶
        assertTrue(M.readTree(text("/guidance?exitId=exit-west")).path("ok").asBoolean());
        assertEquals("exit-west", state().path("guidance").path("exitId").asText());

        JsonNode blk = M.readTree(text("/blockExit?exitId=exit-west"));
        assertTrue(blk.path("ok").asBoolean(), blk.toString());
        assertEquals("exit-west", blk.path("blocked").asText());
        assertEquals(cellsBefore - 2, blk.path("exitCellsRemaining").asInt(), "封堵应以 cell 为单位生效");
        assertEquals(cellsBefore - 2, json("/state").path("exits").size(), "/state 出口集合同步收缩");
        assertFalse(blk.path("activeExits").toString().contains("exit-west"));

        JsonNode again = M.readTree(text("/blockExit?exitId=exit-west"));
        assertFalse(again.path("ok").asBoolean(), "已封闭的出口不可重复封堵");
        assertTrue(again.path("error").asText().contains("已封闭"), again.toString());

        JsonNode bad = M.readTree(text("/blockExit?exitId=no-such-exit"));
        assertFalse(bad.path("ok").asBoolean());
        assertTrue(bad.path("error").asText().contains("未知出口"));

        // 干预记录（JSON Lines）。内核的 agent_reroute 由 ExitBlockTest 单步断言：
        // events.jsonl 只在 finalize 时落盘，本用例不宜为它跑完整场。
        java.util.List<Path> logs = new java.util.ArrayList<Path>();
        try (java.util.stream.Stream<Path> w = Files.walk(tmp.resolve("runs"))) {
            w.forEach(p -> {
                if (p.getFileName().toString().equals("interventions.jsonl")) logs.add(p);
            });
        }
        StringBuilder iv = new StringBuilder();
        for (Path p : logs) iv.append(TextFiles.read(p, StandardCharsets.UTF_8));
        assertTrue(iv.toString().contains("\"type\":\"exit_block\""), "应记录 exit_block: " + iv);
    }

    @Test
    @DisplayName("AC-M1-27d: /state 暴露步数预算体检——remaining 与 step 自洽，耗尽才置 exhausted")
    void budgetExposure() throws Exception {
        // 前面的用例可能把服务留在「已收尾」状态（/state 返回冻结快照），先重载一个干净的 M1 场景
        assertTrue(M.readTree(text("/loadScenario?name=m1-coordinated-open.json")).path("ok").asBoolean());
        JsonNode st = state();
        JsonNode b = st.path("budget");
        assertTrue(b.has("maxSteps") && b.has("step") && b.has("remaining"), "预算字段缺失: " + b);
        int max = b.path("maxSteps").asInt();
        int step = b.path("step").asInt();
        assertEquals(Math.max(0, max - step), b.path("remaining").asInt(), "remaining 必须与 step 自洽");
        assertTrue(b.path("estimatedNeed").asInt() >= 100, "参考步数应有下界");
        assertEquals(step >= max, b.path("exhausted").asBoolean(), "只有撞上限才算耗尽: " + b);
        // 预算是否够用：M1 场景 900 步对 40×24 的楼是够的
        assertTrue(b.path("sufficient").asBoolean(), "M1 场景预算应判为够用: " + b);
    }

    @Test
    @DisplayName("AC-M1-25: 出口给出人类可读名——exits[].label 按方位派生、与 exitId 一一对应、不覆盖 id")
    void exitLabels() throws Exception {
        JsonNode exits = state().path("exits");
        assertTrue(exits.size() > 0, "出口非空");
        // 一个出口可能占多个 cell：label 按 exitId 唯一，多 cell 共享同一个名字
        java.util.Map<String, String> byId = new java.util.HashMap<String, String>();
        for (JsonNode e : exits) {
            String id = e.path("exitId").asText("");
            String label = e.path("label").asText("");
            assertFalse(id.isEmpty(), "出口应带 exitId（指挥面板要按 id 下发）: " + e);
            assertFalse(label.isEmpty(), "出口应带 label: " + e);
            assertTrue(label.matches("[东西南北]侧外门\\d+"), "label 形状应为「西侧外门1」: " + label);
            String prev = byId.put(id, label);
            if (prev != null) {
                assertEquals(prev, label, "同一 exitId 的多个 cell 必须同名: " + id);
            }
        }
        assertEquals(byId.size(), new java.util.HashSet<String>(byId.values()).size(),
                "不同 exitId 的 label 不得重复: " + byId);

        // 方位派生本身（纯函数，越界/贴边也稳定）
        assertEquals("西侧", SimHttpServer.exitSide(0, 5, 80, 37));
        assertEquals("东侧", SimHttpServer.exitSide(79, 5, 80, 37));
        assertEquals("北侧", SimHttpServer.exitSide(40, 0, 80, 37));
        assertEquals("南侧", SimHttpServer.exitSide(40, 36, 80, 37));
        // 平局取西/东（BIM 1F 的两扇西侧外门就在这种情形）
        assertEquals("西侧", SimHttpServer.exitSide(7, 18, 80, 37));
        assertEquals("东侧", SimHttpServer.exitSide(72, 18, 80, 37));
    }

    @Test
    @DisplayName("AC-M1-23: /state 暴露认知等级——persons 形状不变 + personKnowledge 旁路数组；default 全未知")
    void knowledgeExposure() throws Exception {
        // 默认模块：不认识出口，前端应画成普通颜色
        JsonNode defState = state();
        JsonNode defKnow = defState.path("personKnowledge");
        assertEquals(defState.path("persons").size(), defKnow.size(), "旁路数组必须与 persons 等长");
        for (JsonNode p : defState.path("persons")) {
            assertEquals(3, p.size(), "persons 形状必须保持 [x,y,z]: " + p);
        }
        for (JsonNode kl : defKnow) {
            assertEquals(-1, kl.asInt(), "default 模块不得声称认知");
        }
        assertEquals(0, defState.path("knowledge").path("knownActive").asInt());
        assertEquals(defState.path("persons").size(), defState.path("knowledge").path("totalActive").asInt());

        // 协同模块 + 广播：至少有人被标记为「听指挥」，且覆盖率与旁路数组一致
        assertTrue(M.readTree(text("/loadScenario?name=m1-coordinated-open.json")).path("ok").asBoolean());
        assertTrue(M.readTree(text("/guidance?exitId=exit-east")).path("ok").asBoolean());
        int step0 = state().path("step").asInt();
        command("start");
        waitForStep(step0 + 6);
        command("pause");
        JsonNode st = state();
        JsonNode k = st.path("knowledge");
        assertTrue(k.path("totalActive").asInt() > 0, "应有活动人员: " + k);
        assertTrue(k.path("knownActive").asInt() > 0, "广播后应有人已知出口: " + k);
        assertTrue(k.path("guidedKnown").asInt() > 0, "应有人采信被指挥的出口: " + k);
        assertTrue(k.path("guidedKnown").asInt() <= k.path("knownActive").asInt(), "听指挥人数不应超过已知人数");

        int known = 0;
        int guided = 0;
        for (JsonNode kl : st.path("personKnowledge")) {
            int v = kl.asInt();
            assertTrue(v >= -1 && v <= 1, "认知等级越界: " + v);
            if (v >= 0) {
                known++;
            }
            if (v == 1) {
                guided++;
            }
        }
        assertEquals(k.path("knownActive").asInt(), known, "覆盖率读数必须与旁路数组自洽");
        assertEquals(k.path("guidedKnown").asInt(), guided);
        assertTrue(guided > 0, "应能看到听指挥的人（绿色点）");
    }

    @Test
    @DisplayName("V3-17: /state 暴露稳定 personIds 与 personFacing 旁路（与 persons 等长）")
    void agentCamSidecars() throws Exception {
        JsonNode st = state();
        JsonNode persons = st.path("persons");
        JsonNode ids = st.path("personIds");
        JsonNode facing = st.path("personFacing");
        assertTrue(persons.size() > 0, "默认场景应有活动人员");
        assertEquals(persons.size(), ids.size(), "personIds 必须与 persons 等长");
        assertEquals(persons.size(), facing.size(), "personFacing 必须与 persons 等长");
        java.util.Set<String> seen = new java.util.HashSet<String>();
        for (JsonNode id : ids) {
            String v = id.asText();
            assertTrue(v.startsWith("agent-"), "personId 应为稳定 agentId: " + v);
            assertTrue(seen.add(v), "personId 不得重复: " + v);
        }
        for (JsonNode f : facing) {
            int v = f.asInt();
            assertTrue(v >= 0 && v <= 7, "facing 越界: " + v);
        }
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

        // 阶段 1：精确路径的全 0 语义桩已移除，静态目录直出 Python 管线的真文件
        JsonNode sem = json("/ifc_output/semantic_info.json");
        assertTrue(sem.has("voxel_size") && sem.path("voxel_size").asDouble() > 0.0,
                "应直出真 voxel_size，而不是全 0 桩");
        assertEquals(3, sem.path("origin_offset").size());

        // 唯一环境契约：前端只读 /environment，/state 的坐标字段与它同源
        JsonNode env = json("/environment");
        assertEquals("environment-v1", env.path("schema").asText());
        assertTrue(env.path("grid").path("cellSizeM").asDouble() > 0.0);
        assertEquals(3, env.path("world").path("originOffset").size());
        assertTrue(env.path("render").has("modelAvailable"));
        assertEquals(env.path("grid").path("cellSizeM").asDouble(),
                state().path("voxelSize").asDouble(), 1e-9,
                "/state.voxelSize 必须由 /environment 派生，不得另写一套数字");
        assertEquals(env.path("world").path("originOffset").get(0).asDouble(),
                state().path("originOffset").get(0).asDouble(), 1e-9);
    }

    @Test
    @DisplayName("阶段 1: /environment 是唯一环境契约，语义文件不再被全 0 桩覆盖")
    void environmentIsSingleSource() throws Exception {
        JsonNode env = json("/environment");
        assertEquals("environment-v1", env.path("schema").asText());
        assertTrue(env.path("source").asText().length() > 0);
        assertEquals("/state", env.path("links").path("state").asText());
        assertEquals("/ifc_output/building.glb", env.path("render").path("modelUrl").asText());
        assertTrue(env.path("grid").has("nx") && env.path("grid").has("ny")
                && env.path("grid").has("nz") && env.path("grid").has("storeys")
                && env.path("grid").has("exits"));
        assertTrue(env.path("geometry").has("available") && env.path("warnings").isArray());

        // 契约的 originOffset 必须来自真 semantic_info.json，而不是硬编码全 0
        JsonNode sem = json("/ifc_output/semantic_info.json");
        assertEquals(sem.path("origin_offset").get(0).asDouble(),
                env.path("world").path("originOffset").get(0).asDouble(), 1e-9,
                "真 glb 必须配真坐标");
        assertEquals(sem.path("voxel_size").asDouble(),
                env.path("render").path("modelVoxelSize").asDouble(), 1e-9);

        // 跨域：前端可从另一端口读取契约
        HttpResponse<byte[]> preflight = request("OPTIONS", "/environment", null, false);
        assertEquals(204, preflight.statusCode());
        assertEquals("*", preflight.headers().firstValue("Access-Control-Allow-Origin").orElse(""));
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

    // ===== 构件化 V1.1：/components 与 /reconfigure =====

    private JsonNode postJson(String path, String jsonBody) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(base + path))
                .timeout(Duration.ofSeconds(20))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8))
                .build();
        HttpResponse<byte[]> r = client.send(req, HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, r.statusCode(), "POST " + path);
        return M.readTree(new String(r.body(), StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("构件清单：/components 列出智能体/火焰/烟气/设施并标注当前项")
    void componentsListsCurrentAndOptions() throws Exception {
        JsonNode d = json("/components");
        assertTrue(d.path("ok").asBoolean());
        JsonNode cur = d.path("current");
        assertEquals("simplified-fire-v1", cur.path("fire").asText());
        assertEquals("simplified-v1", cur.path("smoke").asText());
        assertEquals("1.0", cur.path("fireVersion").asText());

        JsonNode smokes = d.path("options").path("smoke");
        boolean hasNone = false;
        for (JsonNode n : smokes) {
            if ("none".equals(n.path("id").asText())) {
                hasNone = true;
                assertEquals("fire", n.path("requires").get(0).asText(), "烟气依赖火场能力");
            }
        }
        assertTrue(hasNone, "应列出 none 构件");
        assertTrue(d.path("options").path("facilities").size() >= 4, "设施类型清单应完整");
        assertFalse(d.path("facilitiesEditable").asBoolean(), "设施由场景 JSON 定义，面板只读");

        // 阶段 2/3：环境构件与渲染器清单也由 /components 统一给出
        assertEquals(3, d.path("options").path("environment").size());
        assertEquals(5, d.path("options").path("environmentRenderers").size());
        boolean hasBlenderRenderer = false;
        boolean hasTeachingRenderer = false;
        for (JsonNode r : d.path("options").path("environmentRenderers")) {
            if ("blender-glb".equals(r.path("id").asText())) {
                hasBlenderRenderer = true;
            }
            if ("teaching-glb".equals(r.path("id").asText())) {
                hasTeachingRenderer = true;
            }
        }
        assertTrue(hasBlenderRenderer, "渲染器清单应包含 blender-glb（Blender 外观模型）");
        assertTrue(hasTeachingRenderer, "渲染器清单应包含 teaching-glb（Blender 教学楼）");
        assertTrue(d.path("current").path("environment").asText().length() > 0);
        assertTrue(d.path("selection").asText().contains("env="),
                "环境选择写进 components: 签名段，不改冻结 Schema");
        assertTrue(d.path("environmentReadOnly").asBoolean());
    }

    @Test
    @DisplayName("V3-6: /models 提供 Blender 外观模型 glb（200 + model/gltf-binary），缺失/多段路径 404")
    void modelsRouteServesBlenderGlb() throws Exception {
        HttpResponse<byte[]> r = request("GET", "/models/three_story_building.glb", null, false);
        assertEquals(200, r.statusCode());
        String ct = r.headers().firstValue("Content-Type").orElse("");
        assertTrue(ct.startsWith("model/gltf-binary"), "Content-Type 应为 model/gltf-binary，实际: " + ct);
        byte[] data = bodyOf(r);
        assertTrue(data.length > 1000, "glb 不应为空");
        assertEquals("glTF", new String(data, 0, 4, StandardCharsets.US_ASCII));
        assertEquals(404, request("GET", "/models/missing.glb", null, false).statusCode());
        assertEquals(404, request("GET", "/models/sub/three_story_building.glb", null, false).statusCode());
        // V3-7：教学楼精细模型同样由 /models 提供
        HttpResponse<byte[]> t = request("GET", "/models/teaching_building.glb", null, false);
        assertEquals(200, t.statusCode());
        byte[] tb = bodyOf(t);
        assertTrue(tb.length > 100000, "教学楼 glb 不应为空");
        assertEquals("glTF", new String(tb, 0, 4, StandardCharsets.US_ASCII));
    }

    @Test
    @DisplayName("阶段 1 补齐: /environment 带构件标识、统一尺度、拓扑与 solids")
    void environmentCarriesComponentContract() throws Exception {
        JsonNode env = json("/environment");
        assertTrue(env.path("component").path("id").asText().length() > 0);
        assertEquals("sim-grid-authoritative",
                env.path("world").path("scale").path("policy").asText());
        assertTrue(env.path("world").path("scale").path("voxelsPerSimCell").asDouble() > 0.0);
        assertTrue(env.path("grid").path("passableCount").asInt() > 0);
        assertEquals(64, env.path("grid").path("passabilityHash").asText().length());
        assertTrue(env.path("grid").has("obstacles") && env.path("geometry").has("solids"));
        assertEquals(env.path("grid").path("cellSizeM").asDouble(),
                env.path("world").path("scale").path("cellSizeM").asDouble(), 1e-9,
                "契约内部只允许一个 cellSizeM 口径");
        assertEquals(1, env.path("grid").path("storeys").size(),
                "grid.storeys 是仿真可见楼层，2D 单层引擎恒为 [0]，不能混入 IFC 几何楼层名");
        assertEquals(0, env.path("grid").path("storeys").get(0).asInt());
    }

    @Test
    @DisplayName("阶段 2: 环境构件走 /reconfigure 事务，失败回滚且不清零仿真")
    void environmentComponentSwitchIsTransactional() throws Exception {
        String oldId = json("/environment").path("component").path("id").asText();
        int stepBefore = state().path("step").asInt();

        JsonNode ok = postJson("/reconfigure", "{\"env\":\"procedural-grid-v1\"}");
        assertTrue(ok.path("ok").asBoolean(), ok.toString());
        assertEquals("procedural-grid-v1", ok.path("current").path("environment").asText());
        JsonNode after = json("/environment");
        assertEquals("procedural-grid-v1", after.path("component").path("id").asText());
        assertEquals("procedural-grid", after.path("source").asText());
        assertTrue(after.path("geometry").path("solids").size() > 0,
                "程序化构件必须给前端可拼的 solids");
        assertEquals(stepBefore, state().path("step").asInt(),
                "环境是只读视图，切换不得重建仿真、不得清零状态");

        JsonNode bad = postJson("/reconfigure", "{\"env\":\"no-such-env\"}");
        assertFalse(bad.path("ok").asBoolean());
        assertEquals("MOD-001", bad.path("code").asText());
        assertEquals("procedural-grid-v1",
                json("/environment").path("component").path("id").asText(),
                "非法构件必须回滚到旧契约");

        JsonNode back = postJson("/reconfigure", "{\"env\":\"" + oldId + "\"}");
        assertTrue(back.path("ok").asBoolean(), back.toString());
        assertEquals(oldId, json("/environment").path("component").path("id").asText());
    }

    @Test
    @DisplayName("构件切换：smoke=none 重建成功且可切回")
    void reconfigureSwitchesSmoke() throws Exception {
        JsonNode off = postJson("/reconfigure", "{\"smoke\":\"none\"}");
        assertTrue(off.path("ok").asBoolean(), off.toString());
        assertEquals("none", off.path("current").path("smoke").asText());
        assertEquals("none", json("/components").path("current").path("smoke").asText());

        JsonNode back = postJson("/reconfigure", "{\"smoke\":\"simplified-v1\"}");
        assertTrue(back.path("ok").asBoolean(), back.toString());
        assertEquals("simplified-v1", back.path("current").path("smoke").asText());
    }

    @Test
    @DisplayName("构件切换失败：未知构件返回 MOD-001 且不替换正在跑的引擎")
    void reconfigureRejectsUnknownComponent() throws Exception {
        command("start");
        int stepBefore = state().path("step").asInt();

        JsonNode bad = postJson("/reconfigure", "{\"fire\":\"no-such-fire\"}");
        assertFalse(bad.path("ok").asBoolean());
        assertEquals("MOD-001", bad.path("code").asText());

        // 旧引擎仍在跑：状态接口可用且派生量未被破坏
        JsonNode s = state();
        assertTrue(s.path("total").asInt() > 0);
        assertTrue(s.path("step").asInt() >= stepBefore, "失败的重配不应重置或中断当前仿真");
        assertEquals("simplified-fire-v1", json("/components").path("current").path("fire").asText());
        command("pause");
    }

    @Test
    @DisplayName("AC-M1-34e: /components 的 agentOptions 由模块自述，带类型/范围/单位/说明")
    void componentsExposeSelfDescribedAgentOptions() throws Exception {
        JsonNode opts = json("/components").path("options").path("agentOptions");
        int perceptionCount = 0;
        boolean hasPerAgent = false;
        boolean hasEnum = false;
        for (JsonNode o : opts) {
            if (!"perception".equals(o.path("module").asText())) {
                continue;
            }
            perceptionCount++;
            assertTrue(o.has("type") && o.has("default") && o.has("label"),
                    "面板渲染所需字段缺失：" + o);
            assertTrue(o.has("min") && o.has("max") && o.has("unit") && o.has("help"),
                    "范围/单位/说明必须一并给出（前端据此渲染区间与悬浮提示）：" + o);
            if ("mason.perception.perAgentSmoke".equals(o.path("key").asText())) {
                hasPerAgent = true;
                assertEquals("boolean", o.path("type").asText());
                assertEquals("false", o.path("default").asText(), "默认关，保证既有数值不变");
            }
            if ("mason.perception.fallback".equals(o.path("key").asText())) {
                hasEnum = true;
                assertEquals("enum", o.path("type").asText());
                assertEquals("global", o.path("default").asText(), "默认保持既有行为");
                assertEquals(2, o.path("values").size(), "枚举候选值要下发给前端渲染下拉框");
                assertEquals("global", o.path("values").get(0).asText());
            }
        }
        assertEquals(24, perceptionCount, "十六项感知参数 + 策略零件多选 + 承诺期/信任/就地避险/拥挤减速/参数化停，全部来自 optionSpecs()");
        assertTrue(hasPerAgent, "个体认知开关必须出现在面板清单里");
        assertTrue(hasEnum, "枚举参数要带 values 数组，前端才能出下拉框");

        // 硬编码时代只有四条且无 min/max；自描述后其余模块不声明就一条都不该有
        for (JsonNode o : opts) {
            assertFalse("mock".equals(o.path("module").asText()), "mock 不声明参数，不该出现在清单里");
        }
    }

    @Test
    @DisplayName("AC-M1-34f: /reconfigure 越界参数返回 CFG-009 且不替换正在跑的引擎")
    void reconfigureRejectsOutOfRangeOption() throws Exception {
        command("pause");
        JsonNode before = json("/components").path("current");

        JsonNode bad = postJson("/reconfigure",
                "{\"agents\":\"perception\",\"opts\":{\"mason.perception.radiusCells\":\"0\"}}");
        assertFalse(bad.path("ok").asBoolean(), bad.toString());
        assertEquals("CFG-009", bad.path("code").asText());
        assertTrue(bad.path("error").asText().contains("radiusCells"), bad.toString());

        JsonNode after = json("/components").path("current");
        assertEquals(before.path("agents").asText(), after.path("agents").asText(),
                "校验失败不得切换模块");

        JsonNode badType = postJson("/reconfigure",
                "{\"agents\":\"perception\",\"opts\":{\"mason.perception.smokeAware\":\"yes\"}}");
        assertFalse(badType.path("ok").asBoolean());
        assertEquals("CFG-009", badType.path("code").asText());

        // 未声明的键不阻断，但要在响应里回报，避免"看着改了其实没生效"
        JsonNode unknown = postJson("/reconfigure",
                "{\"agents\":\"perception\",\"opts\":{\"mason.perception.noSuchKey\":\"1\"}}");
        assertTrue(unknown.path("ok").asBoolean(), unknown.toString());
        assertEquals("mason.perception.noSuchKey",
                unknown.path("ignoredOptions").get(0).asText());
        command("pause");
    }

    @Test
    @DisplayName("AC-M1-36b: 策略零件多选下发 values/labels，重建与热改都能改子集")
    void behaviorLayersSelectable() throws Exception {
        command("pause");
        JsonNode comp = json("/components");
        JsonNode layerSpec = null;
        for (JsonNode o : comp.path("options").path("agentOptions")) {
            if ("mason.behavior.layers".equals(o.path("key").asText())
                    && "perception".equals(o.path("module").asText())) {
                layerSpec = o;
            }
        }
        assertNotNull(layerSpec, "perception 必须继承父类的策略零件参数");
        assertEquals("layer", layerSpec.path("type").asText());
        assertEquals(3, layerSpec.path("values").size());
        assertEquals("从众跟随", layerSpec.path("valueLabels").get(0).asText());

        // 重建时只选两个零件
        JsonNode r = postJson("/reconfigure",
                "{\"agents\":\"perception\",\"opts\":{\"mason.behavior.layers\":\"herding,lateral\"}}");
        assertTrue(r.path("ok").asBoolean(), r.toString());
        assertEquals("herding,lateral",
                json("/components").path("current").path("moduleInfo").path("behaviorLayers").asText());

        // 运行中热改去掉从众 → 下一步只按 F/S/C 自选
        JsonNode hot = postJson("/reconfigure",
                "{\"agents\":\"perception\",\"hot\":true,"
                        + "\"opts\":{\"mason.behavior.layers\":\"lateral\"}}");
        assertTrue(hot.path("ok").asBoolean(), hot.toString());
        assertEquals("lateral",
                json("/components").path("current").path("moduleInfo").path("behaviorLayers").asText(),
                "热改后层集合应立刻变化");

        // 全关也合法
        JsonNode off = postJson("/reconfigure",
                "{\"agents\":\"perception\",\"hot\":true,\"opts\":{\"mason.behavior.layers\":\"\"}}");
        assertTrue(off.path("ok").asBoolean(), off.toString());
        assertEquals("", json("/components").path("current").path("moduleInfo").path("behaviorLayers").asText());

        // 未知零件必须在 spec 校验层被拦下
        JsonNode bad = postJson("/reconfigure",
                "{\"agents\":\"perception\",\"hot\":true,\"opts\":{\"mason.behavior.layers\":\"flying\"}}");
        assertFalse(bad.path("ok").asBoolean(), bad.toString());
        assertEquals("CFG-009", bad.path("code").asText());
        command("pause");
    }

    @Test
    @DisplayName("AC-M1-35a: 热改可热参数不重建、不清零，下一步立即生效")
    void hotOptionAppliesWithoutRestart() throws Exception {
        JsonNode seed = postJson("/reconfigure",
                "{\"agents\":\"perception\",\"opts\":{\"mason.perception.radiusCells\":\"12\"}}");
        assertTrue(seed.path("ok").asBoolean(), seed.toString());
        command("start");
        Thread.sleep(1200);
        command("pause");
        int stepBefore = state().path("step").asInt();
        assertTrue(stepBefore > 0, "热改前应已跑了几步，才能证明没被清零");

        JsonNode hot = postJson("/reconfigure",
                "{\"agents\":\"perception\",\"hot\":true,"
                        + "\"opts\":{\"mason.perception.radiusCells\":\"16\"}}");
        assertTrue(hot.path("ok").asBoolean(), hot.toString());
        assertTrue(hot.path("hot").asBoolean());
        assertTrue(Math.abs(hot.path("step").asInt() - stepBefore) <= 1, "热改不得重置步数");
        assertEquals("12", hot.path("previous").path("mason.perception.radiusCells").asText(),
                "要回报改前值，便于面板确认改了什么");
        assertEquals("mason.perception.radiusCells", hot.path("applied").get(0).asText());

        // 仿真状态保留，参数真的进了模块
        assertTrue(Math.abs(state().path("step").asInt() - stepBefore) <= 1, "热改后 step 不应归零");
        JsonNode comp = json("/components");
        assertEquals(16, comp.path("current").path("moduleInfo").path("perceptionRadiusCells").asInt(),
                "模块字段应已更新");
        assertEquals("16", comp.path("agentOptionsHot").path("mason.perception.radiusCells").asText(),
                "运行期覆盖单独一层，与启动配置分开");
        assertEquals("12", comp.path("agentOptionsActive").path("mason.perception.radiusCells").asText(),
                "启动配置层保持原值，热改只落在覆盖层");
        command("pause");
    }

    @Test
    @DisplayName("AC-M1-35b: 非热参数走热改被拒绝，且不动运行中的模块")
    void hotOptionRejectsNonHotKey() throws Exception {
        command("pause");
        JsonNode seed = postJson("/reconfigure", "{\"agents\":\"perception\"}");
        assertTrue(seed.path("ok").asBoolean(), "先切到 perception，才有非热键可拒：" + seed);
        JsonNode d = postJson("/reconfigure",
                "{\"agents\":\"perception\",\"hot\":true,\"opts\":{\"mason.perception.smokeAware\":\"false\"}}");
        assertFalse(d.path("ok").asBoolean(), d.toString());
        assertEquals("CFG-009", d.path("code").asText());
        assertTrue(d.path("error").asText().contains("smokeAware"), d.toString());
        JsonNode comp = json("/components");
        assertTrue(comp.path("current").path("moduleInfo").path("perceptionSmokeAware").asBoolean(true),
                "被拒绝的热改不得改动运行中的模块");
        assertEquals(0, comp.path("agentOptionsHot").size(), "被拒绝时不得留下覆盖记录");
        command("pause");
    }

    @Test
    @DisplayName("AC-23-01: 非 mason.* 键在解析阶段整条丢弃——只有它时拒绝，混在合法键里时静默忽略")
    void hotOptionDropsForeignNamespace() throws Exception {
        command("pause");
        JsonNode seed = postJson("/reconfigure", "{\"agents\":\"perception\"}");
        assertTrue(seed.path("ok").asBoolean(), "先就位 perception：" + seed);

        // 只有外部命名空间：过滤后 opts 为空 → 拒绝，且不留任何覆盖
        JsonNode only = postJson("/reconfigure",
                "{\"agents\":\"perception\",\"hot\":true,\"opts\":{\"foo.bar\":\"1\",\"other.key\":\"2\"}}");
        assertFalse(only.path("ok").asBoolean(), only.toString());
        assertTrue(only.path("error").asText().contains("没有要热改的参数"), only.toString());
        assertEquals(0, json("/components").path("agentOptionsHot").size(),
                "被前缀过滤的键不得留下覆盖记录");

        // 混在合法键里：外部键静默丢弃、合法键照常生效，且不占 ignoredOptions
        int stepBefore = json("/state").path("step").asInt();
        JsonNode mixed = postJson("/reconfigure",
                "{\"agents\":\"perception\",\"hot\":true,"
                        + "\"opts\":{\"foo.bar\":\"1\",\"mason.perception.radiusCells\":\"11\"}}");
        assertTrue(mixed.path("ok").asBoolean(), mixed.toString());
        assertEquals(1, mixed.path("applied").size(), mixed.toString());
        assertEquals("mason.perception.radiusCells", mixed.path("applied").get(0).asText());
        assertEquals(0, mixed.path("ignoredOptions").size(),
                "前缀过滤先于 spec 校验，外部键不该混进 ignoredOptions");
        assertEquals("11", json("/components").path("agentOptionsHot")
                .path("mason.perception.radiusCells").asText(),
                "合法键应落进热改覆盖，与启动配置分开记录");
        assertEquals(stepBefore, mixed.path("step").asInt(), "热改不重置步数");
        command("pause");
    }

    @Test
    @DisplayName("AC-M1-35c: 热改不支持同时切换智能体模块")
    void hotOptionRejectsModuleSwitch() throws Exception {
        command("pause");
        JsonNode seed = postJson("/reconfigure", "{\"agents\":\"perception\"}");
        assertTrue(seed.path("ok").asBoolean(), "先就位 perception，才谈得上切走：" + seed);
        JsonNode d = postJson("/reconfigure",
                "{\"agents\":\"default\",\"hot\":true,\"opts\":{\"mason.perception.radiusCells\":\"8\"}}");
        assertFalse(d.path("ok").asBoolean(), d.toString());
        assertTrue(d.path("error").asText().contains("重建"), d.toString());
        command("pause");
    }

    @Test
    @DisplayName("AC-M1-31: 面板勾选切到 perception 并带参数 → 模块真的按勾选值初始化")
    void reconfigureAppliesAgentOptions() throws Exception {
        command("pause");
        JsonNode d = postJson("/reconfigure",
                "{\"agents\":\"perception\",\"opts\":{"
                        + "\"mason.perception.smokeAware\":\"false\","
                        + "\"mason.perception.radiusCells\":\"3\","
                        + "\"mason.perception.fallback\":\"nearest\"}}");
        assertTrue(d.path("ok").asBoolean(), d.toString());
        assertEquals("perception", d.path("current").path("agents").asText());
        assertEquals("false", d.path("current").path("agentOptions")
                .path("mason.perception.smokeAware").asText());

        JsonNode info = json("/components").path("current").path("moduleInfo");
        assertEquals("perception", json("/components").path("current").path("agents").asText());
        assertFalse(info.path("perceptionSmokeAware").asBoolean(true), "勾选关闭后应是 false");
        assertEquals(3, info.path("perceptionRadiusCells").asInt(), "半径应按面板值初始化");
        assertEquals("nearest", info.path("perceptionFallback").asText(), "枚举参数应真的进模块");

        // 切换到别的模块时参数必须清空，否则会带到下一个 run
        JsonNode back = postJson("/reconfigure", "{\"agents\":\"default\"}");
        assertTrue(back.path("ok").asBoolean(), back.toString());
        JsonNode active = json("/components").path("agentOptionsActive");
        assertEquals(0, active.size(), "换模块后不应残留上一个模块的选项：" + active);
        command("pause");
    }
}




