package com.masonfire.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.masonfire.TestFixtures;
import com.masonfire.util.TextFiles;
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
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * spec §10 的已知缺口：四通道在 **BIM 场景**下的端到端下发与回读。
 *
 * <p>M1 手写场景已由 {@link SimHttpServerTest} 覆盖；BIM 场景此前只有 `.e2e-seq` 的 CDP 手工验证。
 * 这里补上自动化：真实加载 IFC 派生的场景（4 个外门出口），用 HTTP 下发热改 / 广播 / 停令 / 封堵，
 * 再从 `interventions.jsonl` 与 `agent-options-hot.jsonl` 回读——验证的是"指令作用在 IFC 派生的出口上
 * 也成立"，而不是另写一份 M1 场景的重复用例。
 *
 * <p>选 `bim-office-1f-perception.json` 是因为热改需要一个带 `perception` 模块的场景
 * （`mason.perception.radiusCells` 属该模块的自描述参数，default 模块没有这组键）。
 */
class BimRuntimeControlTest {

    private static final ObjectMapper M = new ObjectMapper();
    private static final String SCENARIO = "bim-office-1f-perception.json";

    private SimHttpServer srv;
    private HttpClient client;
    private String base;
    private Path tmp;

    @BeforeEach
    void setUp() throws Exception {
        Path cfg = TestFixtures.scenarioDir("bim", SCENARIO);
        assertNotNull(cfg, "测试资源缺少 BIM 场景 " + SCENARIO);
        tmp = Files.createTempDirectory("masonfire-bim-ctrl");
        srv = new SimHttpServer();
        srv.port = 0;
        srv.scenariosDir = cfg.getParent();
        srv.outRoot = tmp.resolve("runs");
        srv.defaultConfig = cfg;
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
                    try { Files.deleteIfExists(p); } catch (IOException ignored) { /* 残留无碍 */ }
                });
            } catch (IOException ignored) { /* ignore */ }
        }
    }

    @Test
    @DisplayName("spec §10: BIM 场景四通道真下发并落盘（热改/广播/停令/封堵）")
    void fourChannelsOnBimScenario() throws Exception {
        JsonNode load = get("/loadScenario?name=" + SCENARIO);
        assertTrue(load.path("ok").asBoolean(), "BIM 场景应能通过 HTTP 加载: " + load);

        JsonNode exits = get("/state").path("exits");
        assertTrue(exits.size() >= 2, "BIM 1F 应派生出多个外门出口，实际 " + exits.size() + " 个");
        // exits 是按出口 cell 展开的，同一个外门会有多个 cell；按 exitId 去重才拿到"出口"
        java.util.LinkedHashSet<String> ids = new java.util.LinkedHashSet<String>();
        String firstLabel = null;
        for (JsonNode e : exits) {
            String id = e.path("exitId").asText();
            if (!id.isEmpty()) {
                ids.add(id);
                if (firstLabel == null && e.has("label")) {
                    firstLabel = e.path("label").asText();
                }
            }
        }
        assertTrue(ids.size() >= 2, "至少要两个不同出口才能既广播又封堵，实际 " + ids);
        java.util.Iterator<String> it = ids.iterator();
        String e1 = it.next();
        String e2 = it.next();
        assertNotNull(firstLabel, "BIM 派生 id 不可读，必须同时给 label（形如「西侧外门1」）");

        // ① 热改：只写 Hot，不重建、不重置 step
        JsonNode hot = post("/reconfigure",
                "{\"agents\":\"perception\",\"hot\":true,\"opts\":{\"mason.perception.radiusCells\":\"16\"}}");
        assertTrue(hot.path("ok").asBoolean(), hot.toString());
        assertTrue(hot.path("hot").asBoolean(), "必须是热改分支");

        // ② 广播到 IFC 派生出口
        JsonNode gd = get("/guidance?exitId=" + e1);
        assertTrue(gd.path("ok").asBoolean(), gd.toString());
        assertEquals(e1, gd.path("exitId").asText(), "广播必须落在 BIM 出口上");

        // ③ 停令：占空比 + 错相
        JsonNode hold = get("/hold?steps=5&scope=all&period=20&stagger=1");
        assertTrue(hold.path("ok").asBoolean(), hold.toString());
        assertEquals(1, hold.path("orderHoldStagger").asInt());

        // ④ 封堵另一个出口
        JsonNode blk = get("/blockExit?exitId=" + e2);
        assertTrue(blk.path("ok").asBoolean(), blk.toString());

        // 回读：干预日志必须与下发时刻、出口一一对上
        List<Path> logs = collect("interventions.jsonl");
        assertFalse(logs.isEmpty(), "BIM 场景同样必须落盘 interventions.jsonl");
        String guidanceExit = null;
        String blockExit = null;
        List<String> types = new ArrayList<String>();
        for (Path p : logs) {
            for (String line : TextFiles.read(p, StandardCharsets.UTF_8).split("\n")) {
                if (line.trim().isEmpty()) {
                    continue;
                }
                JsonNode o = M.readTree(line);
                String type = o.path("type").asText();
                types.add(type);
                assertTrue(o.path("step").asInt() >= 0, "每条干预都要带时刻: " + line);
                if ("guidance_set".equals(type)) {
                    guidanceExit = o.path("exitId").asText();
                }
                if ("exit_block".equals(type)) {
                    blockExit = o.path("exitId").asText();
                }
            }
        }
        assertTrue(types.contains("hold_duty"), "占空比停令应记为 hold_duty: " + types);
        assertEquals(e1, guidanceExit, "落盘的广播出口必须是 BIM 派生出口");
        assertEquals(e2, blockExit, "落盘的封堵出口必须是 BIM 派生出口");

        // 热改走旁挂文件，不在 interventions.jsonl 里
        List<Path> hotLogs = collect("agent-options-hot.jsonl");
        assertFalse(hotLogs.isEmpty(), "热改必须追加 agent-options-hot.jsonl");
        StringBuilder hotText = new StringBuilder();
        for (Path p : hotLogs) {
            hotText.append(TextFiles.read(p, StandardCharsets.UTF_8));
        }
        assertTrue(hotText.toString().contains("mason.perception.radiusCells"),
                "热改记录应含被改键: " + hotText);

        // 四通道下发后场景仍能推进，不是"下完就死"
        assertEquals(200, command("start"), "start 应被接受");
        int step = 0;
        for (int i = 0; i < 60 && step == 0; i++) {
            Thread.sleep(100);
            step = get("/state").path("step").asInt();
        }
        command("pause");
        assertTrue(step > 0, "四通道下发后仿真应能继续推进，实际 step=" + step);
    }

    private List<Path> collect(String fileName) throws IOException {
        List<Path> out = new ArrayList<Path>();
        try (Stream<Path> w = Files.walk(tmp.resolve("runs"))) {
            w.filter(p -> p.getFileName().toString().equals(fileName)).forEach(out::add);
        }
        return out;
    }

    private JsonNode get(String path) throws Exception {
        HttpResponse<byte[]> r = client.send(
                HttpRequest.newBuilder(URI.create(base + path))
                        .timeout(Duration.ofSeconds(30)).GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, r.statusCode(), "GET " + path);
        return M.readTree(new String(r.body(), StandardCharsets.UTF_8));
    }

    private JsonNode post(String path, String body) throws Exception {
        HttpResponse<byte[]> r = client.send(
                HttpRequest.newBuilder(URI.create(base + path))
                        .timeout(Duration.ofSeconds(30))
                        .header("Content-Type", "application/x-www-form-urlencoded")
                        .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)).build(),
                HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, r.statusCode(), "POST " + path);
        return M.readTree(new String(r.body(), StandardCharsets.UTF_8));
    }

    private int command(String cmd) throws Exception {
        HttpResponse<byte[]> r = client.send(
                HttpRequest.newBuilder(URI.create(base + "/command"))
                        .timeout(Duration.ofSeconds(30))
                        .header("Content-Type", "application/x-www-form-urlencoded")
                        .POST(HttpRequest.BodyPublishers.ofString("cmd=" + cmd, StandardCharsets.UTF_8)).build(),
                HttpResponse.BodyHandlers.ofByteArray());
        return r.statusCode();
    }
}
