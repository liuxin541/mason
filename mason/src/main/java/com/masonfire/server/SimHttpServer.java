package com.masonfire.server;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.masonfire.agent.AgentOutput;
import com.masonfire.config.ConfigLoader;
import com.masonfire.config.ScenarioConfig;
import com.masonfire.core.SimContext;
import com.masonfire.core.SimEngine;
import com.masonfire.grid.Grid2D;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import java.util.zip.GZIPOutputStream;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;

/**
 * M1 Web 前端服务（PRD-PROD v2.6 §17，复用原 {@code fireescape.html}）。
 *
 * <p>设计要点（见 v03-acceptance 评审结论）：<b>不</b>把新引擎塞进遗留 {@code FireEscapeHttpServer}，
 * 而是在 {@code com.masonfire} 包内新建 HTTP 服务，驱动 {@link SimEngine} 并产出与原前端兼容的
 * {@code /state} 契约。原 HTML 为哑客户端，仅轮询 {@code /state} 后绘制火/烟/墙/出口/人员；只要数据同构即可
 * 直接复用，无需改动前端。
 *
 * <p>契约映射（2D 引擎 → 原 3D 体素契约）：
 * <ul>
 *   <li>{@code depth=1, stride=1}（纯 2D，单层楼板）</li>
 *   <li>fire 强度 [0,1] → 温度尺度 [T_AMBIENT=293.15, T_FLAME=1173]，匹配前端火色与烟雾漂移梯度</li>
 *   <li>smoke 浓度 1:1（与遗留 0..1 范围一致）</li>
 *   <li>obstacle：IMPASSABLE→1，其余→0</li>
 *   <li>persons / exits：{@code [x, y, 0]}</li>
 * </ul>
 */
public final class SimHttpServer {

    /** 与原 FireEscape 一致的温度尺度，保证前端火色/烟雾漂移正确。 */
    private static final double T_AMBIENT = 293.15;
    private static final double T_FLAME = 1173.0;

    private static final ObjectMapper mapper = new ObjectMapper();
    final SimController controller = new SimController();
    private HttpServer server;

    // ===== 服务端配置（包级可见，便于同包集成测试直接构造） =====
    int port = 8080;
    Path scenariosDir = Paths.get("scenarios", "m1");
    Path outRoot = Paths.get("runs", "server");
    Path defaultConfig;

    public static void main(String[] args) throws Exception {
        SimHttpServer srv = new SimHttpServer();
        srv.parseArgs(args);
        srv.start();
    }

    private void parseArgs(String[] args) {
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            switch (a) {
                case "--port":   port = Integer.parseInt(args[++i]); break;
                case "--scenarios-dir": scenariosDir = Paths.get(args[++i]); break;
                case "--out":    outRoot = Paths.get(args[++i]); break;
                case "--config": defaultConfig = Paths.get(args[++i]); break;
                case "-h": case "--help":
                    System.out.println("Usage: SimHttpServer --port 8080 --scenarios-dir scenarios/m1 --out runs/server [--config scenarios/m1/m1-smoke-basic.json]");
                    System.exit(0);
                default:
                    // 未知参数忽略
            }
        }
        if (defaultConfig == null) {
            defaultConfig = resolveDefaultScenario();
        }
    }

    /** M1 优先：存在 m1-smoke-basic 则用它，否则取 scenariosDir 下第一个 .json。 */
    private Path resolveDefaultScenario() {
        Path preferred = scenariosDir.resolve("m1-smoke-basic.json");
        if (Files.exists(preferred)) {
            return preferred;
        }
        try (Stream<Path> s = Files.list(scenariosDir)) {
            return s.filter(p -> p.toString().endsWith(".json"))
                    .findFirst().orElse(scenariosDir.resolve("m1-smoke-basic.json"));
        } catch (IOException e) {
            return scenariosDir.resolve("m1-smoke-basic.json");
        }
    }

    void start() throws Exception {
        if (defaultConfig != null) {
            controller.load(defaultConfig, outRoot, false);
        }
        server = HttpServer.create(new InetSocketAddress(port), 0);
        server.createContext("/", new IndexHandler());
        server.createContext("/state", new StateHandler());
        server.createContext("/command", new CommandHandler());
        server.createContext("/scenarios", new ScenariosHandler());
        server.createContext("/loadScenario", new LoadScenarioHandler());
        server.createContext("/loadMap", new LoadMapHandler());
        server.createContext("/smokeVolume", new SmokeVolumeHandler());
        server.createContext("/listMaps", new ListMapsHandler());
        server.createContext("/ifc_output/semantic_info.json", new SemanticInfoHandler());
        // 旧前端的在线画图/存图端点：新引擎是场景 JSON 驱动的确定性仿真，不支持在线改图。
        // 返回 200 + ok:false 而非 404，避免旧前端 JS 抛异常影响主界面。
        ReadOnlyHandler readOnly = new ReadOnlyHandler();
        server.createContext("/setBoundary", readOnly);
        server.createContext("/setFireSources", readOnly);
        server.createContext("/saveMap", readOnly);
        server.createContext("/uploadMapImage", readOnly);
        server.setExecutor(Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "masonfire-http");
            t.setDaemon(true);   // 嵌入式/测试场景可随主线程退出
            return t;
        }));
        server.start();
        System.out.println("masonfire Web 服务已启动: http://localhost:" + actualPort() + "/");
        System.out.println("默认场景: " + defaultConfig);
        System.out.println("场景目录: " + scenariosDir.toAbsolutePath());
    }

    /** 实际监听端口（port=0 时由系统分配，供集成测试使用）。 */
    int actualPort() {
        return server != null ? server.getAddress().getPort() : port;
    }

    /** 停止服务并释放资源；集成测试与嵌入式调用使用。 */
    void stop() {
        if (server != null) {
            server.stop(0);
            server = null;
        }
        controller.shutdown();
    }

    // ============================================================
    // SimController：加载 / 步进 / 自动步进 / 复位 / 终态收尾
    // ============================================================
    final class SimController {
        SimContext ctx;
        SimEngine engine;
        ScenarioConfig cfg;
        Path configPath;
        boolean finalized = false;
        volatile boolean running = false;
        int speed = 4;                 // 每 60ms tick 步进数（约 66 步/秒，便于观察）
        boolean showPersons = true;
        boolean noFire = false;
        /** finalizeRun 会关闭 agent 模块，故收尾前缓存终态画面，保证前端仍能显示最终人员分布。 */
        ObjectNode finalSnapshot;
        private ScheduledExecutorService exec;

        void load(Path configPath, Path outRoot, boolean stripFire) throws Exception {
            stopAuto();
            if (ctx != null) {
                try { ctx.close(); } catch (Exception ignored) { /* 关闭异常不阻断 */ }
            }
            this.configPath = configPath;
            ConfigLoader loader = new ConfigLoader();
            ScenarioConfig loaded = loader.load(configPath);
            if (stripFire) {
                loaded.fireSources.clear();
            }
            this.cfg = loaded;
            this.ctx = new SimContext(loaded, outRoot, "server");
            this.engine = new SimEngine(ctx);
            this.engine.init();
            this.finalized = false;
            this.finalSnapshot = null;
        }

        void reload(boolean stripFire) throws Exception {
            if (configPath != null) {
                load(configPath, outRoot, stripFire);
            }
        }

        /** 单步：推进一次；若终止则停止自动步进（保留模块以便前端继续显示终态）。 */
        void doOneStep() {
            try {
                if (engine.step()) {
                    if (ctx.terminated) {
                        stopAuto();
                    }
                } else {
                    stopAuto();
                }
            } catch (Exception e) {
                running = false;
                if (exec != null) { exec.shutdownNow(); exec = null; }
                System.err.println("SIM-002 stepping failed: " + e.getMessage());
            }
        }

        /** 显式收尾：写出 output.json / 指标并关闭模块（save 命令或嵌入调用）。 */
        void finalizeAndStop() {
            stopAuto();
            if (!finalized) {
                // 关模块前先冻结终态画面，避免 /state 在模块关闭后丢失人员帧。
                finalSnapshot = buildState();
                try {
                    engine.finalizeRun();
                    finalized = true;
                } catch (Exception e) {
                    System.err.println("finalize failed: " + e.getMessage());
                }
                finalSnapshot.put("running", false).put("finalized", finalized);
            }
        }

        /** 对外统一状态：终态后返回冻结快照，否则实时构建。 */
        ObjectNode currentState() {
            return finalSnapshot != null ? finalSnapshot : buildState();
        }

        void startAuto() {
            // 已终态：先重载以便重播
            if (finalized || (ctx != null && ctx.terminated)) {
                try { reload(noFire); } catch (Exception e) { System.err.println("reload failed: " + e.getMessage()); }
            }
            if (running) {
                return;
            }
            running = true;
            exec = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "sim-auto-step");
                t.setDaemon(true);
                return t;
            });
            final int sp = Math.max(1, Math.min(40, speed));
            exec.scheduleWithFixedDelay(() -> {
                if (!running) {
                    return;
                }
                for (int i = 0; i < sp && running; i++) {
                    doOneStep();
                    if (!running) {
                        break;
                    }
                }
            }, 0, 60, TimeUnit.MILLISECONDS);
        }

        void stopAuto() {
            running = false;
            if (exec != null) {
                exec.shutdownNow();
                exec = null;
            }
        }

        void shutdown() {
            stopAuto();
            if (ctx != null) {
                try { ctx.close(); } catch (Exception ignored) { /* ignore */ }
            }
        }

        // ===== 状态序列化（兼容旧前端契约） =====
        ObjectNode buildState() {
            ObjectNode root = mapper.createObjectNode();
            if (ctx == null || cfg == null) {
                root.put("step", 0).put("width", 0).put("height", 0).put("depth", 1).put("stride", 1);
                root.putArray("fire"); root.putArray("smoke"); root.putArray("obstacle");
                root.putArray("inside"); root.putArray("fireSources"); root.putArray("exits");
                root.putArray("floorSlabs"); root.putArray("persons");
                root.put("voxelSize", 0.5).putArray("originOffset");
                root.put("running", false).put("finalized", false);
                return root;
            }
            Grid2D g = ctx.grid;
            int nx = g.nx(), ny = g.ny();
            float[] fire = ctx.fire.intensity();
            double[] smoke = ctx.smoke.field();

            root.put("step", ctx.step);
            root.put("currentTime", ctx.time);
            // 人员计数（含救援队，按非终态区分）
            int total = 0, escaped = 0, dead = 0, active = 0;
            List<int[]> persons = new ArrayList<int[]>();
            try {
                AgentOutput out = ctx.agentModule.collectOutput();
                if (out != null && out.frames != null) {
                    for (AgentOutput.AgentFrame f : out.frames) {
                        if (f.cell == null || f.cell.length != 2) {
                            continue;
                        }
                        total++;
                        boolean term = "evacuated".equals(f.state) || "incapacitated".equals(f.state);
                        if ("evacuated".equals(f.state)) {
                            escaped++;
                        } else if ("incapacitated".equals(f.state)) {
                            dead++;
                        }
                        if (!term) {
                            active++;
                            if (showPersons) {
                                persons.add(new int[]{f.cell[0], f.cell[1]});
                            }
                        }
                    }
                }
            } catch (Exception ignored) {
                // 采样失败不影响状态输出
            }
            root.put("active", active);
            root.put("deadFire", 0);
            root.put("deadSmoke", dead);
            root.put("escaped", escaped);
            root.put("total", total);
            root.put("width", nx);
            root.put("height", ny);
            root.put("depth", 1);
            root.put("stride", 1);   // M1 为 2D 单层，不做体素降采样

            // fire / smoke / obstacle / inside：形状 [z][x][y]
            ArrayNode fireArr = mapper.createArrayNode();
            ArrayNode smokeArr = mapper.createArrayNode();
            ArrayNode obstArr = mapper.createArrayNode();
            ArrayNode insideArr = mapper.createArrayNode();
            ArrayNode fireZ = mapper.createArrayNode();
            ArrayNode smokeZ = mapper.createArrayNode();
            ArrayNode obstZ = mapper.createArrayNode();
            ArrayNode insideZ = mapper.createArrayNode();
            for (int ix = 0; ix < nx; ix++) {
                ArrayNode fireX = mapper.createArrayNode();
                ArrayNode smokeX = mapper.createArrayNode();
                ArrayNode obstX = mapper.createArrayNode();
                ArrayNode insideX = mapper.createArrayNode();
                for (int iy = 0; iy < ny; iy++) {
                    int idx = g.index(ix, iy);
                    byte ct = g.cellTypeAt(idx);
                    boolean wall = ct == Grid2D.IMPASSABLE;
                    double fv = wall ? T_AMBIENT
                            : T_AMBIENT + fire[idx] * (T_FLAME - T_AMBIENT);
                    fireX.add(Math.round(fv * 10.0) / 10.0);
                    smokeX.add(wall ? 0.0 : Math.round(smoke[idx] * 100.0) / 100.0);
                    obstX.add(wall ? 1 : 0);
                    insideX.add(g.isStaticallyPassable(idx) ? 1 : 0);
                }
                fireZ.add(fireX);
                smokeZ.add(smokeX);
                obstZ.add(obstX);
                insideZ.add(insideX);
            }
            fireArr.add(fireZ);
            smokeArr.add(smokeZ);
            obstArr.add(obstZ);
            insideArr.add(insideZ);
            root.set("fire", fireArr);
            root.set("smoke", smokeArr);
            root.set("obstacle", obstArr);
            root.set("inside", insideArr);

            // 火源（legend 信息）
            ArrayNode srcArr = mapper.createArrayNode();
            if (cfg.fireSources != null) {
                for (ScenarioConfig.FireSource fs : cfg.fireSources) {
                    ObjectNode o = mapper.createObjectNode();
                    o.put("x", fs.cell[0]).put("y", fs.cell[1]).put("z", 0);
                    o.put("heatRelease", fs.heatReleaseRate);
                    o.put("flameHeight", 0.0);
                    o.put("plumeRadius", 0.0);
                    srcArr.add(o);
                }
            }
            root.set("fireSources", srcArr);
            root.put("fireSourceCount", srcArr.size());

            // 出口
            ArrayNode exits = mapper.createArrayNode();
            for (int i = 0; i < g.size(); i++) {
                if (g.cellTypeAt(i) == Grid2D.EXIT) {
                    ObjectNode o = mapper.createObjectNode();
                    o.put("x", g.ix(i)).put("y", g.iy(i)).put("z", 0);
                    exits.add(o);
                }
            }
            root.set("exits", exits);

            ArrayNode slabs = mapper.createArrayNode();
            slabs.add(0);
            root.set("floorSlabs", slabs);
            root.put("voxelSize", cfg.grid.cellSizeM);
            ArrayNode oo = mapper.createArrayNode();
            oo.add(0).add(0).add(0);
            root.set("originOffset", oo);

            ArrayNode pers = mapper.createArrayNode();
            for (int[] p : persons) {
                ArrayNode a = mapper.createArrayNode();
                a.add(p[0]).add(p[1]).add(0);
                pers.add(a);
            }
            root.set("persons", pers);

            root.put("running", running);
            root.put("finalized", finalized);
            return root;
        }

        ObjectNode buildSmokeVolume(int stride) {
            ObjectNode root = mapper.createObjectNode();
            if (ctx == null || cfg == null) {
                root.put("width", 0).put("height", 0).put("depth", 0).put("stride", stride);
                root.putArray("smoke"); root.putArray("temp");
                return root;
            }
            Grid2D g = ctx.grid;
            int nx = g.nx(), ny = g.ny(), d = 1;
            int s = Math.max(1, Math.min(8, stride));
            int dw = (nx + s - 1) / s;
            int dh = (ny + s - 1) / s;
            int dd = (d + s - 1) / s;
            float[] smoke = new float[dw * dh * dd];
            float[] temp = new float[dw * dh * dd];
            int idx = 0;
            float[] fire = ctx.fire.intensity();
            double[] smk = ctx.smoke.field();
            for (int z = 0; z < d; z += s) {
                for (int y = 0; y < ny; y += s) {
                    for (int x = 0; x < nx; x += s) {
                        float sMax = 0f;
                        double tMax = T_AMBIENT;
                        for (int k = 0; k < s && z + k < d; k++) {
                            int zz = z + k;
                            for (int j = 0; j < s && y + j < ny; j++) {
                                int yy = y + j;
                                for (int i = 0; i < s && x + i < nx; i++) {
                                    int xx = x + i;
                                    int ci = g.index(xx, yy);
                                    boolean wall = g.cellTypeAt(ci) == Grid2D.IMPASSABLE;
                                    float sv = wall ? 0f : (float) smk[ci];
                                    double tv = wall ? T_AMBIENT
                                            : T_AMBIENT + fire[ci] * (T_FLAME - T_AMBIENT);
                                    if (sv > sMax) {
                                        sMax = sv;
                                    }
                                    if (tv > tMax) {
                                        tMax = tv;
                                    }
                                }
                            }
                        }
                        smoke[idx] = sMax;
                        temp[idx] = (float) tMax;
                        idx++;
                    }
                }
            }
            root.put("width", nx).put("height", ny).put("depth", d).put("stride", s);
            ArrayNode sm = mapper.createArrayNode();
            ArrayNode tp = mapper.createArrayNode();
            for (float v : smoke) {
                sm.add(Math.round(v * 100.0) / 100.0);
            }
            for (float v : temp) {
                tp.add(Math.round(v * 10.0) / 10.0);
            }
            root.set("smoke", sm);
            root.set("temp", tp);
            return root;
        }
    }

    // ============================================================
    // HTTP 处理器
    // ============================================================
    private static byte[] readAll(InputStream is) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int len;
        while ((len = is.read(buf)) != -1) {
            bos.write(buf, 0, len);
        }
        return bos.toByteArray();
    }

    private static void sendJson(HttpExchange ex, ObjectNode json) throws IOException {
        byte[] body = json.toString().getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json;charset=UTF-8");
        String ae = ex.getRequestHeaders().getFirst("Accept-Encoding");
        if (ae != null && ae.toLowerCase().contains("gzip") && body.length > 512) {
            ByteArrayOutputStream gz = new ByteArrayOutputStream(body.length / 2);
            try (GZIPOutputStream g = new GZIPOutputStream(gz)) {
                g.write(body);
            }
            byte[] gzBytes = gz.toByteArray();
            ex.getResponseHeaders().set("Content-Encoding", "gzip");
            ex.sendResponseHeaders(200, gzBytes.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(gzBytes);
            }
        } else {
            ex.sendResponseHeaders(200, body.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(body);
            }
        }
    }

    private static void sendOk(HttpExchange ex) throws IOException {
        ex.sendResponseHeaders(200, 0);
        ex.getResponseBody().close();
    }

    static final class IndexHandler implements HttpHandler {
        private volatile byte[] html;
        @Override
        public void handle(HttpExchange ex) throws IOException {
            if (html == null) {
                html = loadHtml();
            }
            byte[] bytes = html;
            ex.getResponseHeaders().set("Content-Type", "text/html;charset=UTF-8");
            ex.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(bytes);
            }
        }
    }

    /** 复用原 fireescape.html：classpath 资源 → 文件系统 → 系统属性，三种来源任选。 */
    private static byte[] loadHtml() throws IOException {
        String custom = System.getProperty("fireescape.webpage");
        if (custom != null && !custom.isEmpty()) {
            File f = new File(custom);
            if (f.exists()) {
                return Files.readAllBytes(f.toPath());
            }
        }
        File local = new File("fireescape.html");
        if (local.exists()) {
            return Files.readAllBytes(local.toPath());
        }
        try (InputStream is = SimHttpServer.class.getResourceAsStream(
                "/com/masonfire/server/fireescape.html")) {
            if (is != null) {
                return readAll(is);
            }
        }
        throw new FileNotFoundException("未找到 fireescape.html（classpath / 文件 / -Dfireescape.webpage）");
    }

    final class StateHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange ex) throws IOException {
            sendJson(ex, controller.currentState());
        }
    }

    final class SmokeVolumeHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange ex) throws IOException {
            int stride = 2;
            String q = ex.getRequestURI().getQuery();
            if (q != null && q.contains("stride=")) {
                try {
                    stride = Integer.parseInt(q.substring(q.indexOf("stride=") + 7).split("&")[0]);
                } catch (Exception ignored) { /* 默认 2 */ }
            }
            sendJson(ex, controller.buildSmokeVolume(stride));
        }
    }

    private void safeReload(boolean strip) {
        try {
            controller.reload(strip);
        } catch (Exception e) {
            System.err.println("reload failed: " + e.getMessage());
        }
    }

    final class CommandHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange ex) throws IOException {
            if ("POST".equals(ex.getRequestMethod())) {
                String body = new String(readAll(ex.getRequestBody()), StandardCharsets.UTF_8);
                String cmd = body.startsWith("cmd=") ? body.substring(4) : null;
                if (cmd != null) {
                    if (cmd.startsWith("speed_")) {
                        try {
                            controller.speed = Integer.parseInt(cmd.substring(6));
                        } catch (NumberFormatException ignored) { /* keep */ }
                    } else {
                        switch (cmd) {
                            case "start":   controller.startAuto(); break;
                            case "pause":   controller.stopAuto(); break;
                            case "resume":  controller.startAuto(); break;
                            case "step":    controller.stopAuto(); controller.doOneStep(); break;
                            case "reset":   controller.stopAuto(); safeReload(controller.noFire); break;
                            case "save":    controller.finalizeAndStop(); break;
                            case "togglePersons": controller.showPersons = !controller.showPersons; break;
                            case "noFire":  boolean was = controller.running; controller.noFire = true;
                                          controller.stopAuto(); safeReload(true);
                                          if (was) controller.startAuto(); break;
                            case "map_simple":
                            case "map_building":
                                controller.stopAuto();
                                controller.noFire = false;
                                safeReload(false);
                                controller.startAuto();
                                break;
                            default:
                                // 未知命令忽略（兼容前端可能发出的其它指令）
                        }
                    }
                }
            }
            sendOk(ex);
        }
    }

    final class ScenariosHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange ex) throws IOException {
            ObjectNode root = mapper.createObjectNode();
            ArrayNode arr = mapper.createArrayNode();
            if (Files.isDirectory(scenariosDir)) {
                try (Stream<Path> s = Files.list(scenariosDir)) {
                    s.filter(p -> p.toString().endsWith(".json"))
                     .sorted()
                     .forEach(p -> {
                         ObjectNode o = mapper.createObjectNode();
                         o.put("id", p.getFileName().toString());
                         o.put("name", p.getFileName().toString().replace(".json", ""));
                         o.put("file", p.getFileName().toString());
                         arr.add(o);
                     });
                } catch (IOException ignored) { /* 空列表 */ }
            }
            root.set("scenarios", arr);
            sendJson(ex, root);
        }
    }

    final class LoadScenarioHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange ex) throws IOException {
            String q = ex.getRequestURI().getQuery();
            String name = null;
            if (q != null && q.contains("name=")) {
                name = q.substring(q.indexOf("name=") + 5).split("&")[0];
            }
            ObjectNode resp = mapper.createObjectNode();
            if (name == null || name.isEmpty()) {
                resp.put("ok", false).put("error", "missing name");
            } else {
                Path p = scenariosDir.resolve(name);
                if (!name.endsWith(".json")) {
                    p = scenariosDir.resolve(name + ".json");
                }
                if (!Files.exists(p)) {
                    resp.put("ok", false).put("error", "scenario not found: " + name);
                } else {
                    try {
                        controller.stopAuto();
                        controller.noFire = false;
                        controller.load(p, outRoot, false);
                        controller.startAuto();
                        resp.put("ok", true).put("scenario", p.getFileName().toString());
                    } catch (Exception e) {
                        resp.put("ok", false).put("error", e.getMessage());
                    }
                }
            }
            sendJson(ex, resp);
        }
    }

    /** 旧前端「地图列表」→ 复用为 M1 场景列表，使原 UI 无需改动即可切换场景。 */
    final class ListMapsHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange ex) throws IOException {
            ObjectNode root = mapper.createObjectNode();
            ArrayNode maps = root.putArray("maps");
            if (Files.isDirectory(scenariosDir)) {
                try (Stream<Path> s = Files.list(scenariosDir)) {
                    s.filter(p -> p.toString().endsWith(".json"))
                     .sorted()
                     .forEach(p -> maps.add(p.getFileName().toString()));
                } catch (IOException ignored) { /* 空列表 */ }
            }
            sendJson(ex, root);
        }
    }

    /** 旧前端点击「地图」→ 加载同名场景 JSON（与 /loadScenario 等价）。 */
    final class LoadMapHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange ex) throws IOException {
            String q = ex.getRequestURI().getQuery();
            String name = null;
            if (q != null && q.contains("name=")) {
                name = URLDecoder.decode(q.substring(q.indexOf("name=") + 5).split("&")[0],
                        StandardCharsets.UTF_8);
            }
            Path p = (name == null || name.isEmpty()) ? null : scenariosDir.resolve(name);
            if (p == null || !Files.exists(p)) {
                System.err.println("loadMap: scenario not found: " + name);
                sendOk(ex);   // 前端不解析响应体，仅打印日志
                return;
            }
            try {
                controller.stopAuto();
                controller.noFire = false;
                controller.load(p, outRoot, false);
                controller.startAuto();
            } catch (Exception e) {
                System.err.println("loadMap failed: " + e.getMessage());
            }
            sendOk(ex);
        }
    }

    /** 在线画图/存图端点降级：返回 200 + ok:false，避免旧前端因 404 抛异常。 */
    static final class ReadOnlyHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange ex) throws IOException {
            ObjectNode root = mapper.createObjectNode();
            root.put("ok", false);
            root.put("message", "M1 Web 模式为只读场景驱动：在线编辑地图/火源/边界不可用，"
                    + "请编辑 scenarios/m1/*.json 后经 /loadScenario 或 /loadMap 加载");
            sendJson(ex, root);
        }
    }

    static final class SemanticInfoHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange ex) throws IOException {
            ObjectNode root = mapper.createObjectNode();
            ArrayNode slabs = mapper.createArrayNode();
            slabs.add(0);
            root.set("floorSlabs", slabs);
            ArrayNode oo = mapper.createArrayNode();
            oo.add(0).add(0).add(0);
            root.set("originOffset", oo);
            ArrayNode bbox = mapper.createArrayNode();
            bbox.add(0).add(0).add(0).add(0).add(0).add(0);
            root.set("buildingBboxWorld", bbox);
            sendJson(ex, root);
        }
    }
}
