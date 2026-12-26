package com.masonfire.server;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.masonfire.agent.AgentModuleRegistry;
import com.masonfire.agent.AgentOptionSpec;
import com.masonfire.spi.AgentOutput;
import com.masonfire.bim.BuildingGeometry;
import com.masonfire.bim.Solid3D;
import com.masonfire.bim.Storey;
import com.masonfire.config.ConfigException;
import com.masonfire.config.ConfigHasher;
import com.masonfire.config.ConfigLoader;
import com.masonfire.config.ScenarioConfig;
import com.masonfire.env.EnvironmentContract;
import com.masonfire.env.EnvironmentInput;
import com.masonfire.env.EnvironmentRegistry;
import com.masonfire.env.EnvironmentSpec;
import com.masonfire.core.SimContext;
import com.masonfire.core.SimEngine;
import com.masonfire.facility.FacilityType;
import com.masonfire.fire.FireModelRegistry;
import com.masonfire.fire.SmokeModelRegistry;
import com.masonfire.grid.Grid2D;
import com.masonfire.output.RunManifest;
import com.masonfire.util.TextFiles;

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
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
    /** V1.3 M5：LLM 场景生成器（start() 时按 scenariosDir 初始化；未配置 key 时 available=false 直接拒绝）。 */
    private volatile com.masonfire.llm.generator.SceneGenerator generator;
    /** 最近一次生成结果（GET /llm/generate 带回，刷新页面也能看到）。 */
    private volatile ObjectNode lastGenerate;
    /** V3-14：全楼同场 AI 诊断（只读建议；start() 时初始化，无 key 时 available=false）。 */
    private volatile com.masonfire.llm.review.BuildingReviewService buildingReview;
    /** V3-15：仿真复盘报告（只读；start() 时初始化，无 key 时 available=false）。 */
    private volatile com.masonfire.llm.debrief.DebriefService debrief;
    /** 最近一次成功的复盘结果（GET /llm/debrief 带回；切换/重载场景时清空）。 */
    private volatile ObjectNode lastDebrief;
    private volatile long lastDebriefAtMs = 0L;

    // ===== 服务端配置（包级可见，便于同包集成测试直接构造） =====
    int port = 8080;
    Path scenariosDir = Paths.get("scenarios", "m1");
    Path outRoot = Paths.get("runs", "server");
    Path defaultConfig;
    /** 多种子矩阵任务表（{@code /compareMatrix}）；单线程池保证一次只跑一组仿真。 */
    private final java.util.Map<String, CompareJob> jobs = new java.util.concurrent.ConcurrentHashMap<String, CompareJob>();
    private final java.util.concurrent.ExecutorService matrixPool =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "mason-compare-matrix");
                t.setDaemon(true);
                return t;
            });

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

    /** 跨域包装：允许前端从另一端口（老 8088 / 新 8089）访问本服务，实现引擎热切换。 */
    static HttpHandler cors(final HttpHandler h) {
        return new HttpHandler() {
            @Override
            public void handle(HttpExchange ex) throws IOException {
                ex.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
                ex.getResponseHeaders().set("Access-Control-Allow-Methods", "GET, POST, OPTIONS");
                ex.getResponseHeaders().set("Access-Control-Allow-Headers", "Content-Type");
                if ("OPTIONS".equalsIgnoreCase(ex.getRequestMethod())) {
                    ex.sendResponseHeaders(204, -1);
                    ex.close();
                    return;
                }
                h.handle(ex);
            }
        };
    }

    /** /ifc_output/* 静态资源（building.glb、voxel_grid.voxel 等），供前端 Three.js 加载楼体。 */
    static final class StaticDirHandler implements HttpHandler {
        private final String ctx;
        private final File baseDir;

        StaticDirHandler(String ctx, String dir) {
            this.ctx = ctx;
            this.baseDir = new File(dir);
        }

        @Override
        public void handle(HttpExchange ex) throws IOException {
            String path = ex.getRequestURI().getPath();
            if (path.startsWith(ctx)) {
                path = path.substring(ctx.length());
            }
            if (path.startsWith("/")) {
                path = path.substring(1);
            }
            if (path.isEmpty()) {
                ex.sendResponseHeaders(404, -1);
                ex.close();
                return;
            }
            File requested = new File(baseDir, path).getCanonicalFile();
            if (!requested.getPath().startsWith(baseDir.getCanonicalPath())) {
                ex.sendResponseHeaders(403, -1);
                ex.close();
                return;
            }
            if (!requested.exists() || requested.isDirectory()) {
                ex.sendResponseHeaders(404, -1);
                ex.close();
                return;
            }
            byte[] data = Files.readAllBytes(requested.toPath());
            ex.getResponseHeaders().set("Content-Type", guessContentType(requested.getName()));
            ex.getResponseHeaders().set("Content-Length", String.valueOf(data.length));
            ex.sendResponseHeaders(200, data.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(data);
            }
        }
    }

    private static String guessContentType(String name) {
        String lower = name.toLowerCase();
        if (lower.endsWith(".glb") || lower.endsWith(".gltf")) return "model/gltf-binary";
        if (lower.endsWith(".json")) return "application/json;charset=UTF-8";
        if (lower.endsWith(".voxel")) return "application/octet-stream";
        if (lower.endsWith(".png")) return "image/png";
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "image/jpeg";
        if (lower.endsWith(".gif")) return "image/gif";
        if (lower.endsWith(".html")) return "text/html;charset=UTF-8";
        if (lower.endsWith(".js")) return "application/javascript;charset=UTF-8";
        return "application/octet-stream";
    }

    void start() throws Exception {
        if (defaultConfig != null) {
            controller.load(defaultConfig, outRoot, false);
        }
        restoreJobs();
        // V1.3 M5：LLM 场景生成器（产物落 scenariosDir/generated/；模块注册表校验由应用层注入）
        try {
            com.masonfire.llm.generator.SceneGenerator.ModuleValidator mv =
                    new com.masonfire.llm.generator.SceneGenerator.ModuleValidator() {
                        @Override
                        public String check(ScenarioConfig c) {
                            if (c.agents == null) {
                                return null;
                            }
                            String id = c.agents.moduleId == null ? "" : c.agents.moduleId;
                            String ver = com.masonfire.agent.AgentModuleRegistry.versionOf(id);
                            if (ver == null) {
                                return "MOD-001: $.agents.moduleId 未注册的智能体模块: " + id + "（可选 default / coordinated）";
                            }
                            if (c.agents.moduleVersion != null && !c.agents.moduleVersion.isEmpty()
                                    && !c.agents.moduleVersion.equals(ver)) {
                                return "MOD-002: $.agents.moduleVersion 模块 " + id + " 当前版本为 " + ver
                                        + "（删除 moduleVersion 字段或改为 " + ver + "）";
                            }
                            return null;
                        }
                    };
            // 生成整份场景 JSON 比分析/指挥慢：单次超时下限 45s（其余 env 配置不变）
            this.generator = new com.masonfire.llm.generator.SceneGenerator(
                    com.masonfire.llm.LlmClients.fromEnvForGeneration(
                            outRoot.resolve("llm-generate-calls.jsonl"), 45000),
                    new com.masonfire.config.ConfigLoader(),
                    scenariosDir.resolve("generated"), 3, mv);
        } catch (Exception e) {
            this.generator = null;
        }
        // V3-14：全楼同场 AI 诊断（只读；与场景生成同样的独立超时下限 45s；审计落 outRoot/llm-building-review.jsonl）
        try {
            this.buildingReview = new com.masonfire.llm.review.BuildingReviewService(
                    com.masonfire.llm.LlmClients.fromEnvForGeneration(
                            outRoot.resolve("llm-building-review-calls.jsonl"), 45000),
                    outRoot.resolve(com.masonfire.llm.review.BuildingReviewService.AUDIT_FILE));
        } catch (Exception e) {
            this.buildingReview = null;
        }
        // V3-15：仿真复盘报告（只读；独立超时下限 45s；审计落 outRoot/llm-debrief.jsonl）
        try {
            this.debrief = new com.masonfire.llm.debrief.DebriefService(
                    com.masonfire.llm.LlmClients.fromEnvForGeneration(
                            outRoot.resolve("llm-debrief-calls.jsonl"), 45000),
                    outRoot.resolve(com.masonfire.llm.debrief.DebriefService.AUDIT_FILE));
        } catch (Exception e) {
            this.debrief = null;
        }
        server = HttpServer.create(new InetSocketAddress(port), 0);
        server.createContext("/", cors(new IndexHandler()));
        server.createContext("/state", cors(new StateHandler()));
        server.createContext("/command", cors(new CommandHandler()));
        server.createContext("/scenarios", cors(new ScenariosHandler()));
        server.createContext("/loadScenario", cors(new LoadScenarioHandler()));
        BuildingSummaryHandler summaryHandler = new BuildingSummaryHandler();
        server.createContext("/buildingSummary", cors(summaryHandler));
        // V3-13：平面图——折展全楼同场平面（静态折展网格 + 逐时间帧 112 人轨迹 + 楼层/楼梯井元数据）
        server.createContext("/buildingAllPlan", cors(new BuildingAllPlanHandler()));
        server.createContext("/loadMap", cors(new LoadMapHandler()));
        server.createContext("/smokeVolume", cors(new SmokeVolumeHandler()));
        server.createContext("/listMaps", cors(new ListMapsHandler()));
        server.createContext("/bimGeometry", cors(new BimGeometryHandler()));
        // 阶段 1 环境契约：前端唯一的坐标/尺度/模型来源（不再直接读 semantic_info.json）
        server.createContext("/environment", cors(new EnvironmentHandler()));
        // 构件化 V1.1：构件清单与按选择重建引擎（引擎设置面板的「构件」区消费）
        server.createContext("/components", cors(new ComponentsHandler()));
        server.createContext("/modules", cors(new ModulesHandler()));
        server.createContext("/compare", cors(new CompareHandler()));
        server.createContext("/compareMatrix", cors(new CompareMatrixHandler()));
        server.createContext("/cancelMatrix", cors(new CancelMatrixHandler()));
        server.createContext("/guidance", cors(new GuidanceHandler()));
        server.createContext("/blockExit", cors(new BlockExitHandler()));
        server.createContext("/hold", cors(new HoldHandler()));
        server.createContext("/reconfigure", cors(new ReconfigureHandler()));
        // V1.3：LLM 实时分析师（只读旁路；未配置 MASON_LLM_API_KEY 时 /llm/analyze 返回 disabled）
        server.createContext("/llm/advice/latest", cors(new LlmAdviceHandler()));
        server.createContext("/llm/analyze", cors(new LlmAnalyzeHandler()));
        server.createContext("/llm/advice/apply", cors(new LlmAdviceApplyHandler()));
        // V1.3 M4：在线指挥员（off|heuristic|llm；默认 off）
        server.createContext("/llm/commander", cors(new LlmCommanderHandler()));
        // V1.3 M5：LLM 场景生成器（GET 列表+最近结果 / POST {"requirement":"..."} 生成并落盘）
        server.createContext("/llm/generate", cors(new LlmGenerateHandler()));
        // V3-14：全楼同场 AI 诊断（GET 能力/最近结果；POST 汇总四层+折展同场 → LLM 只读诊断）
        server.createContext("/llm/buildingReview", cors(new BuildingReviewHandler(summaryHandler)));
        // V3-15：仿真复盘报告（GET 能力/最近结果/当前运行状态；POST 汇总本次运行事实 → LLM 只读复盘）
        server.createContext("/llm/debrief", cors(new DebriefHandler()));
        // ★ 楼体静态资源：新老引擎共用同一份 glTF（building.glb）与体素文件。
        //   老服务 FireEscapeHttpServer 早就有 /ifc_output 静态目录，新服务此前只暴露了
        //   semantic_info.json 单文件，导致前端切到新引擎时 building.glb 404、楼体消失。
        server.createContext("/ifc_output", cors(new StaticDirHandler("/ifc_output", "ifc_output")));
        // Blender 导出的外观模型（classpath com/masonfire/server/models/*.glb），供前端「Blender 外观模型」渲染器加载
        server.createContext("/models", cors(new ModelsHandler("/models")));
        // ★ 阶段 1：此前这里用精确路径注册了 SemanticInfoHandler，返回全 0 的
        //   originOffset/bbox（且字段名是驼峰，前端读的是 snake_case），按最长前缀匹配
        //   覆盖了静态目录里那份真 semantic_info.json，导致「真 glb 配假坐标」。
        //   现在语义文件由静态目录直出，权威值统一由 /environment 发布。
        // 旧前端的在线画图/存图端点：新引擎是场景 JSON 驱动的确定性仿真，不支持在线改图。
        // 返回 200 + ok:false 而非 404，避免旧前端 JS 抛异常影响主界面。
        ReadOnlyHandler readOnly = new ReadOnlyHandler();
        server.createContext("/setBoundary", cors(readOnly));
        server.createContext("/setFireSources", cors(readOnly));
        server.createContext("/saveMap", cors(readOnly));
        server.createContext("/uploadMapImage", cors(readOnly));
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
        // 先停矩阵任务：只关 server 的话 worker 会继续在后台把 20 局跑完，CPU 白烧、还往 outRoot 写
        boolean hadRunning = false;
        for (CompareJob j : jobs.values()) {
            if ("running".equals(j.state)) {
                j.cancelRequested = true;
                j.runEpoch++;          // 与 /cancelMatrix 同语义：旧 worker 在下一个检查点退出
                j.state = "interrupted";
                persistJob(j);         // 停机是正常退出，落盘成可续跑状态而非 failed
                hadRunning = true;
            }
        }
        matrixPool.shutdown();
        if (hadRunning) {
            try {
                // 给当前正在跑的那一局收尾时间，再强停，避免半截 output 目录
                if (!matrixPool.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS)) {
                    matrixPool.shutdownNow();
                }
            } catch (InterruptedException ie) {
                matrixPool.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }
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
        /** 阶段 1：环境契约缓存；/environment 与 /state 的坐标字段都从这里派生。 */
        EnvironmentSpec environment;
        /** finalizeRun 会关闭 agent 模块，故收尾前缓存终态画面，保证前端仍能显示最终人员分布。 */
        ObjectNode finalSnapshot;
        private ScheduledExecutorService exec;

        /** V1.3：每步局面采样器（注入 {@code ctx.stepObserver}），LLM 分析师只读它的最新摘要。 */
        com.masonfire.llm.digest.DigestCollector digestCollector;
        /** V1.3：实时分析师（只读旁路；未配置 MASON_LLM_API_KEY 时为 disabled，不发起任何调用）。 */
        com.masonfire.llm.advice.AnalystService analyst;
        /** V1.3 M4：在线指挥员（默认 off；heuristic=规则基线，llm=模型指挥，落地走 applyAdviceAction）。 */
        com.masonfire.llm.command.CommanderService commander;

        /** 构件选择（null = 跟随场景文件）；reset/重载时据此重新套用，避免选中项被文件覆盖。 */
        String selAgents;
        String selFire;
        String selSmoke;
        /** 阶段 2：环境构件 id（components.env）；null = 按输入自动选择。 */
        String selEnv;
        /** 场景原始 configHash（未叠加 components: 签名），保证签名可重算、不累积。 */
        String baseConfigHash;
        /** 装载序号：第一次 run 目录用 {@code -server}，之后 {@code -server-rN}，避免重播覆盖。 */
        int loadSeq;
        /**
         * 智能体模块的运行期选项（面板勾选「局部烟感知」等）：随构件切换一起传给
         * {@link SimContext#agentOptions}，重建时生效。空表 = 全按 -D / 默认。
         */
        final java.util.Map<String, String> pendingAgentOptions = new java.util.LinkedHashMap<String, String>();

        /**
         * 运行期热改的覆盖值（不参与 configHash / 不进 manifest）。
         *
         * <p>它只回答"现在这一刻模块实际用的是什么"，与 {@link #pendingAgentOptions}
         * （"启动时配置"）分开维护：重建时清空，面板上以「运行期覆盖」单独展示。
         */
        final java.util.Map<String, String> hotAgentOptions = new java.util.LinkedHashMap<String, String>();

        void load(Path configPath, Path outRoot, boolean stripFire) throws Exception {
            ConfigLoader loader = new ConfigLoader();
            ScenarioConfig loaded = loader.load(configPath);
            if (stripFire) {
                loaded.fireSources.clear();
            }
            applyComponentSelection(loaded);
            this.configPath = configPath;
            loadConfig(loaded, outRoot);
        }

        /**
         * 把面板选择的构件写回配置，并重算 configHash（保持 run 目录可区分）。
         *
         * <p>环境构件不新增 Schema 字段：选择只进 {@code components:} 签名段，
         * 与 fire/smoke/agents 并列；场景 JSON 与 {@code scenario-config.schema.json} 一字不改。
         */
        void applyComponentSelection(ScenarioConfig c) {
            if (c == null) return;
            if (c.configHash != null) {
                this.baseConfigHash = c.configHash;
            }
            if (selAgents == null && selFire == null && selSmoke == null && selEnv == null) {
                return;
            }
            if (selAgents != null) {
                if (c.agents == null) { c.agents = new ScenarioConfig.Agents(); }
                c.agents.moduleId = selAgents;
                // 版本必须跟着 id 走：场景里写的是原模块的版本号，直接换 id 会撞 MOD-002
                String v = AgentModuleRegistry.versionOf(selAgents);
                if (v != null && !"?".equals(v)) {
                    c.agents.moduleVersion = v;
                }
            }
            if (selFire != null) {
                if (c.fire == null) { c.fire = new ScenarioConfig.Fire(); }
                c.fire.modelId = selFire;
            }
            if (selSmoke != null) {
                if (c.smoke == null) { c.smoke = new ScenarioConfig.Smoke(); }
                c.smoke.model = selSmoke;
            }
            String base = baseConfigHash == null ? (c.configHash == null ? "" : c.configHash) : baseConfigHash;
            c.configHash = ConfigHasher.sha256(base + "|" + componentSignature());
        }

        /** components: 选择签名（环境构件与其它三类并列），供 configHash 与 /components 复用。 */
        String componentSignature() {
            String sig = "components:agents=" + (selAgents == null ? "-" : selAgents)
                    + ";fire=" + (selFire == null ? "-" : selFire)
                    + ";smoke=" + (selSmoke == null ? "-" : selSmoke)
                    + ";env=" + (selEnv == null ? "-" : selEnv);
            // 选项也必须进签名：否则"同一切法、不同半径/烟感知"的两组会撞进同一个 run 目录，
            // 复核时根本分不清哪份输出属于哪组参数
            if (!pendingAgentOptions.isEmpty()) {
                java.util.TreeMap<String, String> sorted =
                        new java.util.TreeMap<String, String>(pendingAgentOptions);
                StringBuilder sb = new StringBuilder(sig).append(";opts=");
                for (java.util.Map.Entry<String, String> e : sorted.entrySet()) {
                    sb.append(e.getKey()).append('=').append(e.getValue()).append(',');
                }
                sig = sb.toString();
            }
            return sig;
        }

        /** 当前生效的环境构件 id（未显式选择时按输入自动判定）。 */
        String activeEnvId() {
            return selEnv == null ? EnvironmentRegistry.defaultIdFor(environmentInput()) : selEnv;
        }

        /** 构造环境构件输入：只读 cfg / grid / geometry / ifc_output，绝不改仿真状态。 */
        EnvironmentInput environmentInput() {
            return new EnvironmentInput(cfg, ctx == null ? null : ctx.grid,
                    ctx == null ? null : (BuildingGeometry) ctx.geometry, EnvironmentSpec.defaultBimDir());
        }

        /**
         * 阶段 2：只换环境构件的事务性重建。
         *
         * <p>环境是纯只读视图，换它<b>不清零仿真</b>；但与其它构件一样走事务：
         * 新契约完整构造成功才替换旧契约，任何 MOD-001 / ENV-001 都保留原环境继续跑。
         */
        EnvironmentSpec reconfigureEnvironment(String envId) throws ConfigException {
            if (!EnvironmentRegistry.isKnown(envId)) {
                throw new ConfigException("MOD-001", "components.env",
                        "environment provider not found: " + envId);
            }
            EnvironmentSpec fresh = EnvironmentRegistry.describe(envId, environmentInput());
            if (cfg != null && cfg.geometryPlan != null) {
                fresh.source = "blender-plan";
                fresh.modelUrl = cfg.geometryPlan.modelUrl;
                fresh.modelAvailable = true;
                fresh.modelVoxelSize = cfg.grid.cellSizeM;
                fresh.modelGridDims = new int[]{cfg.grid.nx, cfg.grid.ny, 1};
                fresh.modelFloorSlabs.clear();
                fresh.originOffset = new double[]{0.0, 0.0, 0.0};
                fresh.warnings.removeIf(w -> w != null && (w.contains("semantic_info") || w.contains("building.glb") || w.contains("体素")));
                fresh.warnings.add("模型驱动平面：来自 " + cfg.geometryPlan.sourceModel
                        + "（" + cfg.geometryPlan.nx + "×" + cfg.geometryPlan.ny + "）");
            }
            this.selEnv = envId;
            this.environment = fresh;
            if (cfg != null && baseConfigHash != null) {
                cfg.configHash = ConfigHasher.sha256(baseConfigHash + "|" + componentSignature());
            }
            return fresh;
        }

        /**
         * 用已解析的配置重建引擎（构件切换走这条路径，不再回读场景文件）。
         *
         * <p>事务性：先建新 context/engine，成功后才替换并关闭旧 context。这样构件 id 非法
         * （MOD-001/MOD-002/MOD-003）时旧引擎仍在跑，前端不会因为一次误操作变成空壳。
         *
         * <p>重建使仿真状态归零——构件切换无法避免：{@code SimContext.fire}/{@code smoke}
         * 是 final 字段，模型不能中途替换。
         */
        void loadConfig(ScenarioConfig loaded, Path outRoot) throws Exception {
            // 同一次服务里重播/换场景不能覆盖上一次的结果：每次装载给独立 run 目录后缀
            // （对照实验最怕"第二组把第一组写没了"——BIM 干预实验就踩过）
            loadSeq++;
            String runTag = loadSeq == 1 ? "server" : "server-r" + loadSeq;
            SimContext newCtx = com.masonfire.app.Bootstrap.create(loaded, outRoot, runTag, Paths.get("logs"),
                    pendingAgentOptions);
            // V1.3：注入局面采样器（只读、每 5 步一张不可变摘要卡）；再建引擎，保证首步起就有采样。
            com.masonfire.llm.digest.DigestCollector newCollector = new com.masonfire.llm.digest.DigestCollector();
            newCtx.stepObserver = newCollector;
            SimEngine newEngine = new SimEngine(newCtx);
            newEngine.init();
            // V1.3：实时分析师（只读旁路）。调用与回答录到 <runDir>/llm/calls.jsonl（可回放），
            // 每次分析结果落 <runDir>/llm-analysis.jsonl；未配置 key 时自动 disabled。
            com.masonfire.llm.LlmClient llmClient = com.masonfire.llm.LlmClients.fromEnv(
                    newCtx.runDir.resolve("llm").resolve("calls.jsonl"));
            com.masonfire.llm.advice.AnalystService newAnalyst = new com.masonfire.llm.advice.AnalystService(
                    newCollector, llmClient, newCtx.runDir.resolve("llm-analysis.jsonl"));
            // V1.3 M4：在线指挥员（默认 off）。LLM 决策异步产出、下一步经 controller 收口落地（与人工点击同一条路）。
            com.masonfire.llm.command.CommanderService newCommander = new com.masonfire.llm.command.CommanderService(
                    newCollector, llmClient, newCtx.runDir.resolve("llm-decisions.jsonl"),
                    new com.masonfire.llm.command.CommanderService.Applier() {
                        @Override
                        public String apply(String action, java.util.Map<String, String> params) {
                            return applyAdviceAction(action, params);
                        }
                    });
            EnvironmentSpec newEnv = buildEnvironment(loaded, newCtx);
            stopAuto();
            SimContext old = this.ctx;
            com.masonfire.llm.advice.AnalystService oldAnalyst = this.analyst;
            com.masonfire.llm.command.CommanderService oldCommander = this.commander;
            this.cfg = loaded;
            this.ctx = newCtx;
            this.engine = newEngine;
            this.environment = newEnv;
            this.digestCollector = newCollector;
            this.analyst = newAnalyst;
            this.commander = newCommander;
            this.finalized = false;
            this.finalSnapshot = null;
            lastDebrief = null;
            lastDebriefAtMs = 0L;
            if (oldCommander != null) {
                try { oldCommander.close(); } catch (RuntimeException ignored) { /* 关闭异常不阻断 */ }
            }
            if (oldAnalyst != null) {
                try { oldAnalyst.close(); } catch (RuntimeException ignored) { /* 关闭异常不阻断 */ }
            }
            if (old != null) {
                try { old.close(); } catch (Exception ignored) { /* 关闭异常不阻断 */ }
            }
        }

        /**
         * 阶段 1：把散落三处的环境信息汇总成一份契约。
         * 仿真网格取 {@link Grid2D}，模型世界坐标取唯一的 {@code semantic_info.json}，
         * 3D 增强层取 {@link BuildingGeometry}；三者不再各自对外发布坐标口径。
         */
        EnvironmentSpec buildEnvironment(ScenarioConfig c, SimContext cctx) {
            EnvironmentInput in = new EnvironmentInput(c,
                    cctx == null ? null : cctx.grid,
                    cctx == null ? null : (BuildingGeometry) cctx.geometry,
                    EnvironmentSpec.defaultBimDir());
            String id = selEnv == null ? EnvironmentRegistry.defaultIdFor(in) : selEnv;
            try {
                EnvironmentSpec s = EnvironmentRegistry.describe(id, in);
                s.componentId = id;
                s.componentVersion = nonNull(EnvironmentRegistry.versionOf(id));
                if (c != null && c.geometryPlan != null) {
                    // V3-8：Blender 模型驱动场景——模型 URL / 拓扑来源都以 sidecar 为准
                    s.source = "blender-plan";
                    s.modelUrl = c.geometryPlan.modelUrl;
                    s.modelAvailable = true;
                    s.modelVoxelSize = c.grid.cellSizeM;
                    s.modelGridDims = new int[]{c.grid.nx, c.grid.ny, 1};
                    s.modelFloorSlabs.clear();
                    s.originOffset = new double[]{0.0, 0.0, 0.0};
                    s.warnings.removeIf(w -> w != null && (w.contains("semantic_info") || w.contains("building.glb") || w.contains("体素")));
                    s.warnings.add("模型驱动平面：来自 " + c.geometryPlan.sourceModel
                            + "（" + c.geometryPlan.nx + "×" + c.geometryPlan.ny + "）");
                }
                return s;
            } catch (ConfigException e) {
                // 环境构件是只读视图：装配失败不得阻断仿真启动，降级空契约 + 显式告警。
                EnvironmentSpec s = EnvironmentSpec.create("environment-unavailable", in.bimDir);
                s.componentId = id;
                s.warnings.add("环境构件装配失败：" + e.render() + "；已降级为空契约");
                s.checkScale();
                return s;
            }
        }

        /** /environment 与 /state 共用的契约实例；未加载场景时给一个只读空契约。 */
        EnvironmentSpec environmentSpec() {
            if (environment == null) {
                environment = buildEnvironment(null, null);
            }
            return environment;
        }

        /** /state 的坐标字段也由环境契约派生，避免服务端再出现第二套数字。 */
        void putEnvAlignment(ObjectNode root) {
            EnvironmentSpec s = environmentSpec();
            root.put("voxelSize", s.cellSizeM);
            ArrayNode oo = mapper.createArrayNode();
            oo.add(s.originOffset[0]).add(s.originOffset[1]).add(s.originOffset[2]);
            root.set("originOffset", oo);
        }

        void reload(boolean stripFire) throws Exception {
            if (configPath != null) {
                load(configPath, outRoot, stripFire);
            }
        }

        /** 单步：推进一次；若终止则停止自动步进（保留模块以便前端继续显示终态）。 */
        void doOneStep() {
            try {
                boolean more = engine.step();
                // V1.3：分析旁路按墙钟节流（AnalystService 内部判定），不阻塞步进；异常一律隔离
                com.masonfire.llm.advice.AnalystService a = analyst;
                if (a != null) {
                    try {
                        a.tick();
                    } catch (RuntimeException ignored) { /* 分析旁路失败不影响仿真 */ }
                }
                // V1.3 M4：指挥员（默认 off；heuristic 同步落地，llm 异步决策在下一步的 tick 落地）
                com.masonfire.llm.command.CommanderService cm = commander;
                if (cm != null) {
                    try {
                        cm.tick();
                    } catch (RuntimeException ignored) { /* 指挥旁路失败不影响仿真 */ }
                }
                if (more) {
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

        /** 当前（或最近一次）运行的终止原因；未加载/未终止时为 null。 */
        String manifestReason() {
            return ctx == null || ctx.manifest == null ? null : ctx.manifest.terminationReason;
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

        /**
         * 指挥广播：把 {@code exitId} 设为当前指引（{@code null}/"clear" 表示撤销）。
         *
         * <p>只写 {@link SimContext#guidanceExit} 与版本号，**不直接改任何 agent**——
         * 是否采纳由模块决定（{@code coordinated} 采纳且受信任阈值约束，{@code default} 无感）。
         * 每次下发/撤销都追加一行到 {@code <runDir>/interventions.jsonl}，作为实验记录与论文证据。
         *
         * @return {@code null} 表示成功，否则返回错误码
         */
        String applyGuidance(String exitId) {
            return applyGuidance(exitId, null, null);
        }

        /**
         * 分流指挥：{@code /guidance?exitId=A&exitId2=B&quota=0.5}。
         *
         * <p>单出口指令只能改「终点」，改不了「前 80% 共用主干道」这件事；分流同时改终点
         * 和终点上的负载。{@code exitId2} 为空即退化成单出口（与旧行为逐位一致）。
         */
        String applyGuidance(String exitId, String exitId2, String quotaRaw) {
            if (ctx == null) {
                return "SIM-002: 仿真未加载";
            }
            boolean clear = exitId == null || exitId.isEmpty() || "clear".equalsIgnoreCase(exitId);
            java.util.List<String> ids = ctx.grid.exitIds();
            int idx = -1;
            if (!clear) {
                idx = ids.indexOf(exitId);
                if (idx < 0) {
                    return "CFG-001: 未知出口 " + exitId + "（可用: " + String.join(",", ids) + "）";
                }
            }
            int idx2 = -1;
            double quota = 1.0;
            if (!clear && exitId2 != null && !exitId2.isEmpty()) {
                idx2 = ids.indexOf(exitId2);
                if (idx2 < 0) {
                    return "CFG-001: 未知分流出口 " + exitId2 + "（可用: " + String.join(",", ids) + "）";
                }
                if (idx2 == idx) {
                    return "CFG-001: 分流出口不能与主出口相同";
                }
                if (quotaRaw != null && !quotaRaw.isEmpty()) {
                    try {
                        quota = Double.parseDouble(quotaRaw.trim());
                    } catch (NumberFormatException e) {
                        return "CFG-001: quota 必须是 0..1 的小数";
                    }
                    if (quota < 0.0 || quota > 1.0) {
                        return "CFG-001: quota 必须在 0..1";
                    }
                }
            }
            ctx.guidanceExit = idx;
            ctx.guidanceExit2 = idx2;
            ctx.guidanceQuota = quota;
            ctx.guidanceStep = ctx.step;
            ctx.guidanceVersion++;
            appendIntervention(clear ? "guidance_clear" : (idx2 >= 0 ? "guidance_split" : "guidance_set"),
                    exitId, idx);
            return null;
        }

        /**
         * 指挥停令：{@code /hold?steps=N&scope=all|odd|even}（{@code steps=0} 表示撤销）。
         *
         * <p>与 {@code mason.behavior.holdSteps} 是同一动作、不同决定者：后者由智能体
         * 自己看着前方烟浓度决定要不要等，前者由外部一次下发、没有烟条件。
         * 把两者放在一起比，才能分清「停」这个动作本身有害，还是「自己判断该不该停」
         * 这件事做不好。
         *
         * <p>只写 {@link SimContext} 的停令字段和版本号，不直接改任何 agent——
         * 由模块在下一帧转发给 {@code MovementResolver}，与既有指令通道保持同一收口方式。
         *
         * @return {@code null} 表示成功，否则返回错误码
         */
        String applyHold(String stepsRaw, String scopeRaw) {
            return applyHold(stepsRaw, scopeRaw, null);
        }

        /**
         * 停令的完整形态：{@code /hold?steps=N&scope=...&period=M}。
         *
         * <p>{@code period} 省略或 0 是一次性停令（§50 语义）；非零则变成**占空比**——
         * 每 {@code period} 步停 {@code steps} 步、循环到结束。这条通道的意义是：
         * §50/§51 测到的「停令只会变坏」很可能不是"停"本身有害，而是"停"被做成了常驻状态。
         * 把它做成节拍，它就与 §49 那种自然错峰同构，且相位可以被指挥指定。
         *
         * @return {@code null} 表示成功，否则返回错误码
         */
        String applyHold(String stepsRaw, String scopeRaw, String periodRaw) {
            return applyHold(stepsRaw, scopeRaw, periodRaw, null);
        }

        /**
         * 停令的完整形态：{@code /hold?steps=N&scope=...&period=M&stagger=0|1}。
         *
         * <p>{@code stagger} 只在占空比模式下有意义：0 = 全员同相（一起走走停停），
         * 1 = 按序号错开相位（各停各的节拍）。两者只差一个相位，正好隔离出「错峰」本身。
         */
        String applyHold(String stepsRaw, String scopeRaw, String periodRaw, String staggerRaw) {
            if (ctx == null) {
                return "SIM-002: 仿真未加载";
            }
            com.masonfire.core.HoldSpec spec;
            try {
                spec = com.masonfire.core.HoldSpec.parse(stepsRaw, scopeRaw, periodRaw, staggerRaw);
            } catch (com.masonfire.core.HoldSpec.Invalid e) {
                return e.getMessage();
            }
            ctx.orderHoldSteps = spec.steps;
            ctx.orderHoldScope = spec.scope;
            ctx.orderHoldPeriod = spec.period;
            ctx.orderHoldStagger = spec.stagger;
            ctx.orderHoldStep = ctx.step;
            ctx.orderHoldVersion++;
            appendIntervention(spec.logType(), spec.logDetail(), -1);
            return null;
        }

        /**
         * 人工封堵出口：把该出口的所有 cell 置为不可通行，并交给内核统一收口
         * （{@code exitSetVersion+1} → 模块重算流场/宽度 → 写 {@code agent_reroute}）。
         *
         * <p>与设施 {@code exit-blocker} 走同一条内核路径，避免两套副作用。
         *
         * @return {@code null} 表示成功，否则错误码
         */
        String applyBlockExit(String exitId) {
            if (ctx == null) {
                return "SIM-002: 仿真未加载";
            }
            if (exitId == null || exitId.isEmpty()) {
                return "CFG-001: 缺少 exitId";
            }
            java.util.List<String> ids = ctx.grid.exitIds();
            int idx = ids.indexOf(exitId);
            if (idx < 0) {
                return "CFG-001: 未知出口 " + exitId + "（可用: " + String.join(",", ids) + "）";
            }
            int closed = 0;
            for (int i = 0; i < ctx.grid.size(); i++) {
                if (ctx.grid.exitIndexAt(i) == idx && ctx.grid.clearExitAt(i)) {
                    closed++;
                }
            }
            if (closed == 0) {
                return "SIM-002: 出口 " + exitId + " 已封闭";
            }
            // 正在引导的出口被堵上：指引随之失效，否则会把人往墙里赶
            if (ctx.guidanceExit == idx) {
                ctx.guidanceExit = -1;
                ctx.guidanceVersion++;
            }
            ctx.pendingExitChange = true;
            appendIntervention("exit_block", exitId, idx);
            return null;
        }

        /**
         * V1.3：把一条 AI 分析建议映射到既有干预通道（与人工点击走同一收口，副作用一致）。
         *
         * <p>动作白名单与参数夹紧已在 {@code AdviceParser} 做过一遍；这里是**第二遍**按 controller
         * 自己的入参语义校验（出口是否存在、hold 参数是否满足 HoldSpec 约束），非法输入一律返回错误码不落状态。
         *
         * @return null 表示成功，否则错误码
         */
        String applyAdviceAction(String action, com.fasterxml.jackson.databind.JsonNode params) {
            if (ctx == null) {
                return "SIM-002: 仿真未加载";
            }
            if (action == null || action.isEmpty()) {
                return "CFG-001: 缺少 action";
            }
            switch (action) {
                case "guidance":
                    return applyGuidance(jsonText(params, "exitId"), jsonText(params, "exitId2"), jsonText(params, "quota"));
                case "clearGuidance":
                    return applyGuidance(null, null, null);
                case "hold":
                    return applyHold(jsonText(params, "steps"), jsonText(params, "scope"),
                            jsonText(params, "period"), jsonText(params, "stagger"));
                case "clearHold":
                    return applyHold("0", "all", null, null);
                case "blockExit":
                    return applyBlockExit(jsonText(params, "exitId"));
                default:
                    return "CFG-001: 未知动作 " + action;
            }
        }

        /** V1.3 M4：Map 入参重载（指挥员的 Applier 用它把规范化后的字符串参数交给既有收口）。 */
        String applyAdviceAction(String action, java.util.Map<String, String> params) {
            return applyAdviceAction(action, paramNode(params));
        }

        private com.fasterxml.jackson.databind.node.ObjectNode paramNode(java.util.Map<String, String> params) {
            com.fasterxml.jackson.databind.node.ObjectNode o = mapper.createObjectNode();
            if (params != null) {
                for (java.util.Map.Entry<String, String> e : params.entrySet()) {
                    if (e.getValue() == null) {
                        o.putNull(e.getKey());
                    } else {
                        o.put(e.getKey(), e.getValue());
                    }
                }
            }
            return o;
        }

        private String jsonText(com.fasterxml.jackson.databind.JsonNode n, String key) {
            if (n == null || !n.isObject()) {
                return null;
            }
            com.fasterxml.jackson.databind.JsonNode v = n.get(key);
            return v == null || v.isNull() ? null : v.asText();
        }

        /** 追加一条干预记录（JSON Lines）；写失败不影响仿真。 */
        private void appendIntervention(String type, String exitId, int exitIndex) {
            if (ctx == null || ctx.runDir == null) {
                return;
            }
            try {
                ObjectNode o = mapper.createObjectNode();
                o.put("step", ctx.step);
                o.put("time", Math.round(ctx.time * 1000.0) / 1000.0);
                o.put("type", type);
                if (exitId != null && !exitId.isEmpty()) {
                    o.put("exitId", exitId);
                }
                o.put("exitIndex", exitIndex);
                o.put("module", ctx.agentModule == null ? "" : ctx.agentModule.id());
                o.put("applied", ctx.agentModule != null && ctx.agentModule.consumesGuidance());
                TextFiles.write(ctx.runDir.resolve("interventions.jsonl"),
                        mapper.writeValueAsString(o) + System.lineSeparator(),
                        java.nio.charset.StandardCharsets.UTF_8,
                        java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
            } catch (Exception ignored) {
                // 干预日志是旁路证据，写不进去也不影响跑数
            }
        }

        void shutdown() {
            stopAuto();
            com.masonfire.llm.command.CommanderService cm = this.commander;
            this.commander = null;
            if (cm != null) {
                try { cm.close(); } catch (RuntimeException ignored) { /* ignore */ }
            }
            com.masonfire.llm.advice.AnalystService a = this.analyst;
            this.analyst = null;
            if (a != null) {
                try { a.close(); } catch (RuntimeException ignored) { /* ignore */ }
            }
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
                root.putArray("personIds"); root.putArray("personFacing");
                putEnvAlignment(root);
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
            ArrayNode persIds = mapper.createArrayNode();
            ArrayNode persFacing = mapper.createArrayNode();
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
                                // 第 4 位是该 agent 的认知等级（-1 未知 / 0 已知出口 / 1 已知被指挥出口）
                                persons.add(new int[]{f.cell[0], f.cell[1],
                                        ctx.agentModule.knowledgeLevel(f.agentId)});
                                // V3-17：与 persons 等长的旁路数组，供第一视角小窗稳定跟随 + 朝向（不改变 persons 形状）
                                persIds.add(f.agentId);
                                persFacing.add(f.facing & 7);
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
            java.util.List<String> exitIds = g.exitIds();
            java.util.Map<String, Integer> sideSeq = new java.util.HashMap<String, Integer>();
            java.util.Map<String, String> labels = new java.util.HashMap<String, String>();
            if (cfg.geometryPlan != null && cfg.geometryPlan.exits != null) {
                // V3-8：Blender 模型驱动的出口直接使用模型语义名（正面/背面/左侧/右侧出口）
                for (com.masonfire.bim.BlenderPlan.ExitDef ed : cfg.geometryPlan.exits) {
                    if (ed.exitId != null && ed.label != null && !ed.label.isEmpty()) {
                        labels.put(ed.exitId, ed.label);
                    }
                }
            }
            for (int i = 0; i < g.size(); i++) {
                if (g.cellTypeAt(i) == Grid2D.EXIT) {
                    String side = exitSide(g.ix(i), g.iy(i), g.nx(), g.ny());
                    Integer n = sideSeq.get(side);
                    sideSeq.put(side, n == null ? 1 : n + 1);
                    short ei = g.exitIndexAt(i);
                    if (ei >= 0 && ei < exitIds.size() && !labels.containsKey(exitIds.get(ei))) {
                        labels.put(exitIds.get(ei), side + "外门" + (n == null ? 1 : n + 1));
                    }
                }
            }
            for (int i = 0; i < g.size(); i++) {
                if (g.cellTypeAt(i) == Grid2D.EXIT) {
                    ObjectNode o = mapper.createObjectNode();
                    o.put("x", g.ix(i)).put("y", g.iy(i)).put("z", 0);
                    // 出口 id 同时给出：指挥面板按 id 下发引导，前端不必自己反推
                    short ei = g.exitIndexAt(i);
                    if (ei >= 0 && ei < exitIds.size()) {
                        String id = exitIds.get(ei);
                        o.put("exitId", id);
                        // 人类可读名（"西侧外门1"）：BIM 派生 id 形如 bim-exit-041970，面板不可读
                        String label = labels.get(id);
                        if (label != null) {
                            o.put("label", label);
                        }
                    }
                    exits.add(o);
                }
            }
            root.set("exits", exits);

            ArrayNode slabs = mapper.createArrayNode();
            slabs.add(0);
            root.set("floorSlabs", slabs);
            putEnvAlignment(root);

            ArrayNode pers = mapper.createArrayNode();
            ArrayNode persKnow = mapper.createArrayNode();
            int knownActive = 0, guidedKnown = 0;
            for (int[] p : persons) {
                ArrayNode a = mapper.createArrayNode();
                int kl = p.length > 2 ? p[2] : -1;
                // persons 形状保持 [x,y,z] 不变（旧前端契约），认知等级走同长度的旁路数组
                a.add(p[0]).add(p[1]).add(0);
                pers.add(a);
                persKnow.add(kl);
                if (kl >= 0) {
                    knownActive++;
                }
                if (kl == 1) {
                    guidedKnown++;
                }
            }
            root.set("persons", pers);
            root.set("personKnowledge", persKnow);
            root.set("personIds", persIds);
            root.set("personFacing", persFacing);
            // 认知覆盖率（活动人员中已知出口 / 已知指挥出口的人数），供面板读数
            ObjectNode know = root.putObject("knowledge");
            know.put("knownActive", knownActive);
            know.put("guidedKnown", guidedKnown);
            know.put("totalActive", persons.size());

            root.put("running", running);
            root.put("finalized", finalized);
            // 步数预算体检（旁路只读）：面板据此显示"步数 616/1500"，并在耗尽时说明原因
            if (ctx != null) {
                int maxSteps = ctx.config.simulation.maxSteps;
                ObjectNode bud = root.putObject("budget");
                bud.put("maxSteps", maxSteps);
                bud.put("step", ctx.step);
                bud.put("remaining", Math.max(0, maxSteps - ctx.step));
                bud.put("estimatedNeed", ctx.stepBudgetEstimate);
                bud.put("sufficient", com.masonfire.core.StepBudget.sufficient(maxSteps, ctx.stepBudgetEstimate));
                String reason = manifestReason();
                // 注意：manifest 在构造时把 terminationReason 预置成 "max_steps"（占位约定），
                // 未终止时不能信它，必须叠 ctx.terminated
                bud.put("terminationReason", ctx.terminated && reason != null ? reason : "");
                bud.put("exhausted", ctx.terminated && "max_steps".equals(reason));
            }
            // 指挥广播回显（不影响既有字段语义；无广播时 exitId 为 null）
            ObjectNode gd = root.putObject("guidance");
            if (ctx != null && ctx.guidanceExit >= 0) {
                java.util.List<String> ids = ctx.grid.exitIds();
                gd.put("exitId", ctx.guidanceExit < ids.size() ? ids.get(ctx.guidanceExit) : null);
                gd.put("exitIndex", ctx.guidanceExit);
                gd.put("step", ctx.guidanceStep);
                if (ctx.guidanceExit2 >= 0 && ctx.guidanceExit2 < ids.size()) {
                    gd.put("exitId2", ids.get(ctx.guidanceExit2));
                    gd.put("exitIndex2", ctx.guidanceExit2);
                    gd.put("quota", ctx.guidanceQuota);
                }
            } else {
                gd.putNull("exitId");
                gd.put("exitIndex", -1);
                gd.put("step", -1);
            }
            gd.put("consumedByModule", ctx != null && ctx.agentModule != null
                    && ctx.agentModule.consumesGuidance());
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
        /** classpath 资源（开发期 target/classes 下的文件）的最后修改时间；jar 内为 -1。 */
        private volatile long htmlStamp = -1;

        @Override
        public void handle(HttpExchange ex) throws IOException {
            long stamp = sourceStamp();
            if (html == null || (stamp > 0 && stamp != htmlStamp)) {
                html = loadHtml();
                htmlStamp = stamp;
            }
            byte[] bytes = html;
            ex.getResponseHeaders().set("Content-Type", "text/html;charset=UTF-8");
            // 页面是开发期资产：不缓存，避免"改了 resources 但浏览器还是旧页面"（历史坑）
            ex.getResponseHeaders().set("Cache-Control", "no-store");
            ex.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(bytes);
            }
        }

        /** 资源若是普通文件（target/classes 的开发期拷贝），返回 mtime；jar 内返回 -1。 */
        private static long sourceStamp() {
            try {
                java.net.URL u = SimHttpServer.class.getResource("/com/masonfire/server/fireescape.html");
                if (u != null && "file".equals(u.getProtocol())) {
                    return new File(u.toURI()).lastModified();
                }
            } catch (Exception ignored) {
                // 取不到时间戳就退回"首次加载后一直用缓存"的旧行为
            }
            return -1;
        }
    }

    /**
     * 复用原 fireescape.html：**classpath 资源是唯一生效来源**。
     *
     * <p>查找顺序统一由 {@link WebAssets} 负责：{@code -Dfireescape.webpage} → classpath 规范目录
     * （{@code /com/masonfire/server/}）→ classpath 根 → 工作目录同名文件（兜底，仅当 classpath 缺失）。
     * 早期实现把工作目录副本排在 classpath 之前，导致「改了 resources 里的页面但浏览器毫无变化」——
     * 因为仓库里同时存在多份同名副本。现行顺序配合启动日志（打印实际来源）消除该隐患。
     *
     * <p>顺序同时被历史原型 {@code sim.app.fireescape.FireEscapeHttpServer} 复用，
     * 避免两处各自维护一套查找逻辑（那是 88348f0a 之后原型起不来的直接原因）。
     */
    private static byte[] loadHtml() throws IOException {
        return WebAssets.load("fireescape.html");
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
                        String module = queryParam(q, "module");
                        String flow = queryParam(q, "exitFlow");
                        String coordErr = applyCoordinatedParams(q);
                        if (coordErr != null) {
                            resp.put("ok", false).put("error", coordErr);
                            sendJson(ex, resp);
                            return;
                        }
                        if (flow != null && !flow.isEmpty()) {
                            System.setProperty("mason.exitflow.enabled", flow);
                        }
                        p = materializeVariant(p, module);
                        controller.stopAuto();
                        controller.noFire = false;
                        controller.load(p, outRoot, false);
                        controller.startAuto();
                        resp.put("ok", true).put("scenario", p.getFileName().toString());
                        resp.put("module", module == null ? "" : module);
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
                        StandardCharsets.UTF_8.name());
            }
            Path p = (name == null || name.isEmpty()) ? null : scenariosDir.resolve(name);
            if (p == null || !Files.exists(p)) {
                System.err.println("loadMap: scenario not found: " + name);
                sendOk(ex);   // 前端不解析响应体，仅打印日志
                return;
            }
            try {
                // 对照实验：可选换模块 + 可选打开出口通行模型（默认沿用当前设置）+ 可选协同参数
                String module = queryParam(q, "module");
                String flow = queryParam(q, "exitFlow");
                String coordErr = applyCoordinatedParams(q);
                if (coordErr != null) {
                    System.err.println("loadMap: " + coordErr);
                    sendOk(ex);
                    return;
                }
                if (flow != null && !flow.isEmpty()) {
                    System.setProperty("mason.exitflow.enabled", flow);
                }
                p = materializeVariant(p, module);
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
    /**
     * GET /components：列出可装配构件（智能体 / 火焰 / 烟气 / 设施），标注当前生效项与依赖。
     *
     * <p>版本与依赖取自注册表元信息，不实例化模型（避免为了"展示"就分配全场数组）。
     * 设施只读：一个设施需要位置、量级等 spec，不是"勾一个类型"就能造出来的，真正生效的
     * 设施由场景 JSON 的 {@code facilities[]} 定义。
     */
    /**
     * 多种子矩阵对比（异步）：一次提交「场景 × 模块 × 种子」的批量实验，前端轮询进度与结果。
     *
     * <p>{@code POST /compareMatrix?name=&seeds=1,7,20261209&exitFlow=true} 返回 {@code jobId}；
     * {@code GET /compareMatrix?jobId=...} 返回 {@code state}（{@code running|done|failed|cancelled|interrupted}）、
     * {@code progress/total}、逐行 {@code rows} 与按模块聚合的 {@code summary}。
     * 任务在单线程池串行执行，避免并发压满 CPU。
     *
     * <p><b>持久化</b>：每次状态变化与每跑完一行都写 {@code <outRoot>/_matrix/<jobId>/job.json}；
     * 进程重启时扫描该目录恢复任务，原为 {@code running} 的标记为 {@code interrupted}（不自动续跑，
     * 避免重启后静默压满机器），可用 {@code POST /compareMatrix?jobId=...&resume=1} 显式续跑，
     * 续跑跳过 {@code rows} 里已完成的「模块 × 种子」组合。
     */
    static final class CompareJob {
        final String id;
        final String scenario;
        final boolean exitFlow;
        final List<Long> seeds;
        final int total;
        final long createdAt = System.currentTimeMillis();
        volatile long updatedAt = createdAt;
        volatile String state = "running";
        volatile int progress;
        volatile String error;
        /** 取消请求：worker 在每个组合开始前检查，命中即停在当前进度。 */
        volatile boolean cancelRequested;
        /**
         * 运行代次：取消/续跑都会自增，旧 worker 在下一个检查点发现代次不符即静默退出，
         * 避免「续跑已提交、旧 worker 还在继续跑」的重复执行。
         */
        volatile int runEpoch;
        final ArrayNode rows;
        final ObjectNode summary;

        CompareJob(String id, String scenario, boolean exitFlow, List<Long> seeds, ArrayNode rows, ObjectNode summary) {
            this.id = id;
            this.scenario = scenario;
            this.exitFlow = exitFlow;
            this.seeds = seeds;
            this.rows = rows;
            this.summary = summary;
            this.total = seeds.size() * 2;
        }

        /** 已完成组合的键集合（{@code module|seed}），用于续跑去重。 */
        java.util.Set<String> doneKeys() {
            java.util.Set<String> done = new java.util.HashSet<String>();
            synchronized (this) {
                for (com.fasterxml.jackson.databind.JsonNode r : rows) {
                    done.add(r.path("module").asText() + "|" + r.path("seed").asText());
                }
            }
            return done;
        }
    }

    final class CompareMatrixHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange ex) throws IOException {
            String q = ex.getRequestURI().getQuery();
            String jobId = queryParam(q, "jobId");
            ObjectNode resp = mapper.createObjectNode();
            if (jobId != null && !jobId.isEmpty()) {
                CompareJob job = jobs.get(jobId);
                if (job == null) {
                    resp.put("ok", false).put("error", "job not found: " + jobId);
                    sendJson(ex, resp);
                    return;
                }
                // 注意 Boolean.parseBoolean("1") 为 false：前端与脚本习惯写 resume=1，两种都要认
                String resumeFlag = String.valueOf(queryParam(q, "resume"));
                boolean resume = "1".equals(resumeFlag) || Boolean.parseBoolean(resumeFlag);
                if (resume) {
                    if (!"interrupted".equals(job.state) && !"cancelled".equals(job.state)
                            && !"failed".equals(job.state)) {
                        resp.put("ok", false).put("error", "job not resumable: state=" + job.state);
                        sendJson(ex, resp);
                        return;
                    }
                    Path src = scenariosDir.resolve(job.scenario);
                    if (!Files.exists(src)) {
                        resp.put("ok", false).put("error", "scenario not found: " + job.scenario);
                        sendJson(ex, resp);
                        return;
                    }
                    job.cancelRequested = false;
                    job.runEpoch++;
                    job.error = null;
                    job.state = "running";
                    persistJob(job);
                    final Path fSrc = src;
                    matrixPool.submit(() -> runMatrix(job, fSrc));
                    resp.put("ok", true).put("resumed", true).put("jobId", job.id).put("total", job.total);
                    sendJson(ex, resp);
                    return;
                }
                resp.put("ok", true);
                resp.put("jobId", job.id);
                resp.put("scenario", job.scenario);
                resp.put("exitFlow", job.exitFlow);
                resp.put("state", job.state);
                resp.put("progress", job.progress);
                resp.put("total", job.total);
                if (job.error != null) {
                    resp.put("error", job.error);
                }
                resp.set("rows", job.rows);
                resp.set("summary", job.summary);
                sendJson(ex, resp);
                return;
            }

            String name = queryParam(q, "name");
            if (name == null || name.isEmpty()) {
                resp.put("ok", false).put("error", "missing name");
                sendJson(ex, resp);
                return;
            }
            Path src = scenariosDir.resolve(name.endsWith(".json") ? name : name + ".json");
            if (!Files.exists(src)) {
                resp.put("ok", false).put("error", "scenario not found: " + name);
                sendJson(ex, resp);
                return;
            }
            boolean exitFlow = Boolean.parseBoolean(String.valueOf(queryParam(q, "exitFlow")));
            String seedsText = queryParam(q, "seeds");
            List<Long> seeds = new ArrayList<Long>();
            if (seedsText != null && !seedsText.isEmpty()) {
                for (String s : seedsText.split(",")) {
                    String t = s.trim();
                    if (!t.isEmpty()) {
                        try {
                            seeds.add(Long.parseLong(t));
                        } catch (NumberFormatException ignored) { /* 跳过非法项 */ }
                    }
                }
            }
            if (seeds.isEmpty()) {
                seeds.add(1L);
            }
            if (seeds.size() > 10) {
                seeds = seeds.subList(0, 10);   // 防止一次提交过大把机器压住
            }

            String id = "job-" + System.currentTimeMillis() + "-" + Integer.toHexString((int) (Math.random() * 0xffff));
            CompareJob job = new CompareJob(id, src.getFileName().toString(), exitFlow, seeds,
                    mapper.createArrayNode(), mapper.createObjectNode());
            jobs.put(id, job);
            persistJob(job);
            final Path fSrc = src;
            matrixPool.submit(() -> runMatrix(job, fSrc));
            resp.put("ok", true).put("jobId", id).put("total", job.total);
            sendJson(ex, resp);
        }
    }

    /**
     * {@code POST|GET /cancelMatrix?jobId=...}：请求取消。
     *
     * <p>worker 在每个「模块 × 种子」组合开始前检查标志，因此排队中的任务立即停在 0 进度，
     * 正在跑的组合会跑完当前这一局（单局 1~2 s）再停；已结束的任务返回 {@code ok:false} 并带当前 state。
     */
    final class CancelMatrixHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange ex) throws IOException {
            String q = ex.getRequestURI().getQuery();
            String jobId = queryParam(q, "jobId");
            ObjectNode resp = mapper.createObjectNode();
            CompareJob job = (jobId == null || jobId.isEmpty()) ? null : jobs.get(jobId);
            if (job == null) {
                resp.put("ok", false).put("error", "job not found: " + jobId);
                sendJson(ex, resp);
                return;
            }
            if ("done".equals(job.state) || "failed".equals(job.state) || "cancelled".equals(job.state)) {
                resp.put("ok", false).put("error", "job already finished").put("state", job.state)
                        .put("jobId", job.id);
                sendJson(ex, resp);
                return;
            }
            job.cancelRequested = true;
            job.runEpoch++;
            job.state = "cancelled";
            persistJob(job);
            resp.put("ok", true).put("jobId", job.id).put("state", job.state)
                    .put("progress", job.progress).put("total", job.total);
            sendJson(ex, resp);
        }
    }

    /**
     * 指挥广播端点：{@code GET/POST /guidance?exitId=E1} 下发，{@code ?exitId=clear} 撤销。
     *
     * <p>语义是"宣布"而非"命令"：接口只写 {@link SimContext#guidanceExit}，
     * 是否采纳取决于当前模块（{@code coordinated} 读、{@code default} 不读）。
     * 每次调用追加一行 {@code interventions.jsonl}，便于把干预写进实验记录。
     */
    final class GuidanceHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange ex) throws IOException {
            String q = ex.getRequestURI().getQuery();
            String exitId = queryParam(q, "exitId");
            String exitId2 = queryParam(q, "exitId2");
            String quota = queryParam(q, "quota");
            ObjectNode resp = mapper.createObjectNode();
            String err = controller.applyGuidance(exitId, exitId2, quota);
            if (err != null) {
                resp.put("ok", false).put("error", err);
                sendJson(ex, resp);
                return;
            }
            SimContext c = controller.ctx;
            resp.put("ok", true);
            resp.put("step", c.step);
            if (c.guidanceExit >= 0) {
                java.util.List<String> ids = c.grid.exitIds();
                resp.put("exitId", c.guidanceExit < ids.size() ? ids.get(c.guidanceExit) : null);
                resp.put("exitIndex", c.guidanceExit);
            } else {
                resp.putNull("exitId");
                resp.put("exitIndex", -1);
            }
            if (c.guidanceExit >= 0 && c.guidanceExit2 >= 0) {
                java.util.List<String> ids2 = c.grid.exitIds();
                resp.put("exitId2", c.guidanceExit2 < ids2.size() ? ids2.get(c.guidanceExit2) : null);
                resp.put("exitIndex2", c.guidanceExit2);
                resp.put("quota", c.guidanceQuota);
            }
            resp.put("consumedByModule", c.agentModule != null && c.agentModule.consumesGuidance());
            resp.put("interventions", "interventions.jsonl");
            sendJson(ex, resp);
        }
    }

    /**
     * 停令端点：{@code GET/POST /hold?steps=15&scope=all|odd|even}。
     *
     * <p>这是第三个"指挥动作"，与广播（改终点）、封堵（改可通行）并列，但它改的是**时间**：
     * 前两者动的是"往哪走"，这个动的是"走不走"。语义上它是命令而非宣布——
     * 指令一旦下发，每个被选中的智能体各自消耗步数，用完自动恢复，不需要第二次交互。
     */
    final class HoldHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange ex) throws IOException {
            String q = ex.getRequestURI().getQuery();
            String steps = queryParam(q, "steps");
            String scope = queryParam(q, "scope");
            String period = queryParam(q, "period");
            String stagger = queryParam(q, "stagger");
            ObjectNode resp = mapper.createObjectNode();
            String err = controller.applyHold(steps, scope, period, stagger);
            if (err != null) {
                resp.put("ok", false).put("error", err);
                sendJson(ex, resp);
                return;
            }
            SimContext c = controller.ctx;
            resp.put("ok", true);
            resp.put("step", c.step);
            resp.put("orderHoldSteps", c.orderHoldSteps);
            resp.put("orderHoldScope", c.orderHoldScope);
            resp.put("orderHoldPeriod", c.orderHoldPeriod);
            resp.put("orderHoldStagger", c.orderHoldStagger);
            resp.put("orderHoldStep", c.orderHoldStep);
            resp.put("consumedByModule", c.agentModule != null);
            resp.put("interventions", "interventions.jsonl");
            sendJson(ex, resp);
        }
    }

    /**
     * 出口封堵端点：{@code GET/POST /blockExit?exitId=E1}。
     *
     * <p>与设施 {@code exit-blocker} 同一内核路径（置 cell 不可通行 + 版本号 +1 + L1 重算），
     * 属"指挥员现场决策"这条线；不可恢复（重新开启出口需要重建 cell 类型，留待 V1.2）。
     */
    final class BlockExitHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange ex) throws IOException {
            String q = ex.getRequestURI().getQuery();
            String exitId = queryParam(q, "exitId");
            ObjectNode resp = mapper.createObjectNode();
            String err = controller.applyBlockExit(exitId);
            if (err != null) {
                resp.put("ok", false).put("error", err);
                sendJson(ex, resp);
                return;
            }
            SimContext c = controller.ctx;
            int remaining = 0;
            java.util.Set<String> alive = new java.util.HashSet<String>();
            for (int i = 0; i < c.grid.size(); i++) {
                String id = c.grid.exitIdAt(i);
                if (id != null) {
                    remaining++;
                    alive.add(id);
                }
            }
            resp.put("ok", true);
            resp.put("blocked", exitId);
            resp.put("step", c.step);
            resp.put("exitCellsRemaining", remaining);
            ArrayNode arr = resp.putArray("activeExits");
            for (String id : alive) {
                arr.add(id);
            }
            resp.put("interventions", "interventions.jsonl");
            sendJson(ex, resp);
        }
    }

    /**
     * V1.3：{@code GET /llm/advice/latest} —— 最近一次 AI 态势分析结果。
     *
     * <p>返回体 = {@code AnalystService.View} 的 JSON（enabled/status/step/advice/...）+ 最新局面摘要卡
     * （{@code digest}）。未配置 LLM 时 {@code enabled=false,status="disabled"}，前端据此隐藏侧栏。
     */
    final class LlmAdviceHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange ex) throws IOException {
            ObjectNode resp = mapper.createObjectNode();
            com.masonfire.llm.advice.AnalystService a = controller.analyst;
            if (a == null) {
                resp.put("enabled", false).put("status", "no_run");
            } else {
                resp.setAll(a.latestJson());
            }
            com.masonfire.llm.digest.StateDigest d = controller.digestCollector == null
                    ? null : controller.digestCollector.latest();
            if (d != null) {
                resp.set("digest", d.toJson());
            }
            sendJson(ex, resp);
        }
    }

    /**
     * V1.3：{@code POST /llm/analyze} —— 立即分析当前局面（强制刷新，忽略节流间隔）。
     * 返回 {@code ok} 表示请求已受理；结果随后由 {@code /llm/advice/latest} 轮询。
     */
    final class LlmAnalyzeHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange ex) throws IOException {
            ObjectNode resp = mapper.createObjectNode();
            com.masonfire.llm.advice.AnalystService a = controller.analyst;
            if (a == null || !a.available()) {
                resp.put("ok", false).put("enabled", false).put("status", "disabled")
                        .put("error", "LLM 未配置：在项目根目录 config/llm.properties 写 apiKey（或设置环境变量 " + com.masonfire.llm.LlmConfig.ENV_API_KEY + "）后重启服务");
                sendJson(ex, resp);
                return;
            }
            boolean submitted = a.request(true);
            resp.put("ok", submitted).put("enabled", true).put("status", a.latest().status);
            sendJson(ex, resp);
        }
    }

    /**
     * V1.3：{@code POST /llm/advice/apply} —— 采纳一条 AI 建议。
     *
     * <p>请求体：{@code {"action":"guidance","params":{"exitId":"E1"}}}；
     * 走与人工点击完全相同的 controller 通道（第二遍校验在 {@code applyAdviceAction}）；
     * 采纳记录落 {@code <runDir>/llm-applied.jsonl}。
     */
    final class LlmAdviceApplyHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange ex) throws IOException {
            ObjectNode resp = mapper.createObjectNode();
            String body = new String(readAll(ex.getRequestBody()), StandardCharsets.UTF_8);
            String action = null;
            com.fasterxml.jackson.databind.JsonNode params = null;
            try {
                com.fasterxml.jackson.databind.JsonNode root = mapper.readTree(body == null ? "" : body);
                if (root != null && root.isObject()) {
                    action = root.path("action").asText("");
                    params = root.get("params");
                }
            } catch (Exception e) {
                resp.put("ok", false).put("error", "JSON 解析失败: " + e.getMessage());
                sendJson(ex, resp);
                return;
            }
            String err = controller.applyAdviceAction(action, params);
            resp.put("ok", err == null);
            if (err != null) {
                resp.put("error", err);
            } else {
                resp.put("step", controller.ctx == null ? -1 : controller.ctx.step);
            }
            recordApplied(action, params, err);
            sendJson(ex, resp);
        }
    }

    /** V1.3：采纳记录落 {@code <runDir>/llm-applied.jsonl}（采纳率统计与复盘用）；写失败不影响响应。 */
    private void recordApplied(String action, com.fasterxml.jackson.databind.JsonNode params, String err) {
        try {
            SimContext c = controller.ctx;
            if (c == null || c.runDir == null) {
                return;
            }
            ObjectNode o = mapper.createObjectNode();
            o.put("step", c.step);
            o.put("at", java.time.OffsetDateTime.now().format(java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME));
            o.put("action", action == null ? "" : action);
            o.put("params", params == null ? "{}" : mapper.writeValueAsString(params));
            o.put("ok", err == null);
            if (err != null) {
                o.put("error", err);
            }
            TextFiles.write(c.runDir.resolve("llm-applied.jsonl"),
                    mapper.writeValueAsString(o) + System.lineSeparator(),
                    StandardCharsets.UTF_8,
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
        } catch (Exception ignored) {
            // 记录失败不影响采纳结果
        }
    }

    /**
     * V1.3 M5：{@code GET /llm/generate} 列出已生成场景与最近一次结果；{@code POST /llm/generate}
     * （JSON 体 {@code {"requirement":"..."}}）同步生成并校验（错误回喂自修复 ≤3 轮），
     * 成功时落 {@code scenariosDir/generated/<id>.json}。响应体与
     * {@link com.masonfire.llm.generator.SceneGenerator.Result#toJson()} 一致，另带 {@code name}
     * （相对 scenariosDir 的路径，可直接传给 {@code /loadScenario?name=}）。
     */
    final class LlmGenerateHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange ex) throws IOException {
            ObjectNode resp = mapper.createObjectNode();
            com.masonfire.llm.generator.SceneGenerator g = generator;
            boolean enabled = g != null && g.available();
            if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
                resp.put("ok", true);
                resp.put("enabled", enabled);
                if (!enabled) {
                    resp.put("hint", "未配置 LLM：在项目根目录 config/llm.properties 写 apiKey（或设置 " + com.masonfire.llm.LlmConfig.ENV_API_KEY
                            + "）后重启服务即可启用场景生成");
                }
                ArrayNode arr = mapper.createArrayNode();
                if (g != null) {
                    for (String f : g.listGenerated()) {
                        ObjectNode o = mapper.createObjectNode();
                        o.put("file", f);
                        o.put("name", "generated/" + f);
                        o.put("scenarioId", f.endsWith(".json") ? f.substring(0, f.length() - 5) : f);
                        arr.add(o);
                    }
                }
                resp.set("generated", arr);
                ObjectNode last = lastGenerate;
                if (last != null) {
                    resp.set("last", last.deepCopy());
                }
                sendJson(ex, resp);
                return;
            }
            String body = new String(readAll(ex.getRequestBody()), StandardCharsets.UTF_8);
            String requirement = "";
            try {
                com.fasterxml.jackson.databind.JsonNode root = mapper.readTree(body == null ? "" : body);
                if (root != null && root.isObject()) {
                    requirement = root.path("requirement").asText("");
                }
            } catch (Exception e) {
                resp.put("ok", false).put("error", "JSON 解析失败: " + e.getMessage());
                sendJson(ex, resp);
                return;
            }
            if (g == null) {
                resp.put("ok", false).put("enabled", false).put("error", "SIM-002: 场景生成器未初始化");
                sendJson(ex, resp);
                return;
            }
            com.masonfire.llm.generator.SceneGenerator.Result r = g.generate(requirement);
            ObjectNode out = r.toJson();
            out.put("enabled", enabled);
            if (r.ok) {
                out.put("name", "generated/" + r.file);
            } else if (!enabled) {
                out.put("hint", "未配置 LLM：在项目根目录 config/llm.properties 写 apiKey（或设置 " + com.masonfire.llm.LlmConfig.ENV_API_KEY
                        + "）后重启服务即可启用场景生成");
            }
            lastGenerate = out;
            sendJson(ex, out);
        }
    }

    /**
     * V1.3 M4：{@code GET /llm/commander} 查状态；{@code POST /llm/commander?mode=off|heuristic|llm} 切换模式。
     *
     * <p>默认 off（不改变任何既有数值）。切到 llm 但未配置 MASON_LLM_API_KEY 时返回 ok=false 并保持原模式；
     * 响应体始终带回完整状态（mode / decisions / actionsApplied / lastDecision / lastError ...）。
     */
    final class LlmCommanderHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange ex) throws IOException {
            ObjectNode resp = mapper.createObjectNode();
            com.masonfire.llm.command.CommanderService c = controller.commander;
            String q = ex.getRequestURI().getQuery();
            String mode = queryParam(q, "mode");
            boolean set = "POST".equalsIgnoreCase(ex.getRequestMethod()) && mode != null && !mode.isEmpty();
            if (c == null) {
                resp.put("mode", "off").put("llmAvailable", false).put("decisions", 0).put("actionsApplied", 0);
                if (set) {
                    resp.put("ok", false).put("error", "SIM-002: 仿真未加载");
                }
                sendJson(ex, resp);
                return;
            }
            if (set) {
                boolean ok = c.setMode(mode);
                resp.put("ok", ok);
                if (!ok) {
                    resp.put("error", c.statusJson().path("lastError").asText("未知错误"));
                }
            }
            resp.setAll(c.statusJson());
            c.withHint(resp);
            sendJson(ex, resp);
        }
    }

    /**
     * 出口方位名（西/东/北/南），用于面板可读标签：取该格到四条边界的最短距离。
     *
     * <p>只做显示，不参与任何通行/选择逻辑；M1 手写场景的 {@code exit-west} 等语义 id 不受影响。
     */
    static String exitSide(int x, int y, int nx, int ny) {
        int dl = x;
        int dr = nx - 1 - x;
        int dt = y;
        int db = ny - 1 - y;
        int m = Math.min(Math.min(dl, dr), Math.min(dt, db));
        if (m == dl) {
            return "西侧";
        }
        if (m == dr) {
            return "东侧";
        }
        if (m == dt) {
            return "北侧";
        }
        return "南侧";
    }

    /** 把任务状态与逐行结果落盘；失败不影响跑数（持久化是旁路）。 */
    private void persistJob(CompareJob job) {
        try {
            Path dir = outRoot.resolve("_matrix").resolve(job.id);
            Files.createDirectories(dir);
            ObjectNode o = mapper.createObjectNode();
            o.put("jobId", job.id);
            o.put("scenario", job.scenario);
            o.put("exitFlow", job.exitFlow);
            ArrayNode ss = o.putArray("seeds");
            for (Long s : job.seeds) {
                ss.add(s);
            }
            o.put("state", job.state);
            o.put("progress", job.progress);
            o.put("total", job.total);
            o.put("createdAt", job.createdAt);
            job.updatedAt = System.currentTimeMillis();
            o.put("updatedAt", job.updatedAt);
            if (job.error != null) {
                o.put("error", job.error);
            }
            synchronized (job) {
                o.set("rows", job.rows.deepCopy());
                o.set("summary", job.summary.deepCopy());
            }
            mapper.writerWithDefaultPrettyPrinter().writeValue(dir.resolve("job.json").toFile(), o);
        } catch (Exception ignored) {
            // 落盘失败只影响重启恢复能力，不中断仿真
        }
    }

    /**
     * 启动时扫描 {@code <outRoot>/_matrix/*}{@code /job.json} 恢复任务表。
     *
     * <p>原 state 为 {@code running} 的任务标记为 {@code interrupted}：进程已经没了，续跑得由人显式发起。
     */
    private void restoreJobs() {
        Path dir = outRoot.resolve("_matrix");
        if (!Files.isDirectory(dir)) {
            return;
        }
        int restored = 0;
        try (java.util.stream.Stream<Path> s = Files.list(dir)) {
            for (Path d : (Iterable<Path>) s.sorted()::iterator) {
                Path jf = d.resolve("job.json");
                if (!Files.isRegularFile(jf)) {
                    continue;
                }
                try {
                    com.fasterxml.jackson.databind.JsonNode o =
                            mapper.readTree(TextFiles.read(jf, StandardCharsets.UTF_8));
                    List<Long> seeds = new ArrayList<Long>();
                    for (com.fasterxml.jackson.databind.JsonNode n : o.path("seeds")) {
                        seeds.add(n.asLong());
                    }
                    if (seeds.isEmpty()) {
                        continue;
                    }
                    ArrayNode rows = o.has("rows") && o.get("rows").isArray()
                            ? (ArrayNode) o.get("rows").deepCopy() : mapper.createArrayNode();
                    ObjectNode summary = o.has("summary") && o.get("summary").isObject()
                            ? (ObjectNode) o.get("summary").deepCopy() : mapper.createObjectNode();
                    String id = o.path("jobId").asText(d.getFileName().toString());
                    CompareJob job = new CompareJob(id, o.path("scenario").asText(), o.path("exitFlow").asBoolean(true),
                            seeds, rows, summary);
                    job.state = o.path("state").asText("interrupted");
                    job.progress = o.path("progress").asInt(rows.size());
                    if (o.hasNonNull("error")) {
                        job.error = o.path("error").asText();
                    }
                    jobs.put(job.id, job);
                    if ("running".equals(job.state)) {
                        job.state = "interrupted";
                        persistJob(job);
                    }
                    restored++;
                } catch (Exception ignored) {
                    // 单份损坏不影响其它任务
                }
            }
        } catch (IOException ignored) {
            return;
        }
        if (restored > 0) {
            System.out.println("[matrix] 已恢复 " + restored + " 个历史任务（running → interrupted，可显式 resume）");
        }
    }

    /**
     * 顺序跑完 job 的剩余组合（跳过 rows 里已完成的），边跑边填 rows/summary，最后置 state。
     *
     * <p>每个组合开始前检查 {@link CompareJob#cancelRequested}，命中即停；每行跑完落盘一次。
     */
    private void runMatrix(CompareJob job, Path src) {
        final int myEpoch = ++job.runEpoch;
        String prevFlow = System.getProperty("mason.exitflow.enabled");
        try {
            System.setProperty("mason.exitflow.enabled", Boolean.toString(job.exitFlow));
            Path runRoot = outRoot.resolve("_matrix").resolve(job.id);
            Files.createDirectories(runRoot);
            java.util.Set<String> done = job.doneKeys();
            for (String module : new String[]{"default", "coordinated"}) {
                for (Long seed : job.seeds) {
                    if (job.runEpoch != myEpoch) {
                        return;      // 已被取消/续跑接管，静默退出
                    }
                    if (job.cancelRequested) {
                        job.state = "cancelled";
                        return;
                    }
                    if (done.contains(module + "|" + seed)) {
                        continue;
                    }
                    ObjectNode row = runModuleVariant(src, module, String.valueOf(seed), runRoot);
                    synchronized (job) {
                        job.rows.add(row);
                        job.progress = job.rows.size();
                    }
                    persistJob(job);
                }
            }
            buildMatrixSummary(job);
            // 取消恰好落在最后一局之后：进度已满就按完成算，别报 cancelled 误导
            job.state = (job.cancelRequested && job.progress < job.total) ? "cancelled" : "done";
        } catch (Exception e) {
            job.error = String.valueOf(e.getMessage());
            job.state = "failed";
        } finally {
            persistJob(job);
            if (prevFlow == null) {
                System.clearProperty("mason.exitflow.enabled");
            } else {
                System.setProperty("mason.exitflow.enabled", prevFlow);
            }
        }
    }

    /** 按模块聚合成「均值」：撤离人数、完成时间（仅统计已完成）、改选次数。 */
    private void buildMatrixSummary(CompareJob job) {
        for (String module : new String[]{"default", "coordinated"}) {
            double evac = 0, reroute = 0, time = 0;
            int n = 0, completed = 0;
            synchronized (job) {
                for (com.fasterxml.jackson.databind.JsonNode r : job.rows) {
                    if (!module.equals(r.path("module").asText())) {
                        continue;
                    }
                    n++;
                    evac += r.path("evacuated").asDouble();
                    reroute += r.path("rerouteAvg").asDouble();
                    double t = r.path("evacCompletionTime").asDouble(-1.0);
                    if (t > 0) {
                        time += t;
                        completed++;
                    }
                }
            }
            if (n == 0) {
                continue;
            }
            ObjectNode agg = job.summary.putObject(module);
            agg.put("runs", n);
            agg.put("evacuatedAvg", Math.round(evac / n * 100.0) / 100.0);
            agg.put("rerouteAvg", Math.round(reroute / n * 100.0) / 100.0);
            agg.put("completedRuns", completed);
            agg.put("evacTimeAvg", completed == 0 ? -1.0 : Math.round(time / completed * 100.0) / 100.0);
        }
    }

    /**
     * GET /compare?name=&lt;场景&gt;&amp;exitFlow=true|false&amp;seed=N
     *
     * <p>同一场景、同一随机种子，分别用 {@code default} 与 {@code coordinated} 各跑一次，
     * 直接返回可对照的指标表：完成状态、完成时间、撤离人数、改选均值、失能人数。
     * 两次运行写入 {@code <outRoot>/_compare/<时间戳>/<模块>/}，互不覆盖，也不动源场景。
     *
     * <p>同步执行并串行化（同一时刻只跑一组），避免并发重负载；单场景规模建议 ≤100 agent。
     */
    final class CompareHandler implements HttpHandler {
        private final Object lock = new Object();

        @Override
        public void handle(HttpExchange ex) throws IOException {
            String q = ex.getRequestURI().getQuery();
            String name = queryParam(q, "name");
            boolean exitFlow = Boolean.parseBoolean(String.valueOf(queryParam(q, "exitFlow")));
            String seedText = queryParam(q, "seed");
            ObjectNode resp = mapper.createObjectNode();
            if (name == null || name.isEmpty()) {
                resp.put("ok", false).put("error", "missing name");
                sendJson(ex, resp);
                return;
            }
            Path src = scenariosDir.resolve(name.endsWith(".json") ? name : name + ".json");
            if (!Files.exists(src)) {
                resp.put("ok", false).put("error", "scenario not found: " + name);
                sendJson(ex, resp);
                return;
            }
            String prevFlow = System.getProperty("mason.exitflow.enabled");
            synchronized (lock) {
                try {
                    System.setProperty("mason.exitflow.enabled", Boolean.toString(exitFlow));
                    Path runRoot = outRoot.resolve("_compare")
                            .resolve(new java.text.SimpleDateFormat("yyyyMMdd-HHmmss").format(new java.util.Date()));
                    Files.createDirectories(runRoot);
                    ArrayNode rows = resp.putArray("rows");
                    for (String module : new String[]{"default", "coordinated"}) {
                        rows.add(runModuleVariant(src, module, seedText, runRoot));
                    }
                    resp.put("ok", true);
                    resp.put("scenario", src.getFileName().toString());
                    resp.put("exitFlow", exitFlow);
                    resp.put("outDir", runRoot.toAbsolutePath().toString());
                } catch (Exception e) {
                    resp.put("ok", false).put("error", String.valueOf(e.getMessage()));
                } finally {
                    if (prevFlow == null) {
                        System.clearProperty("mason.exitflow.enabled");
                    } else {
                        System.setProperty("mason.exitflow.enabled", prevFlow);
                    }
                }
            }
            sendJson(ex, resp);
        }
    }

    /**
     * GET /buildingSummary?base=teaching-building
     *
     * <p>V3-10：把同一栋楼的各层模型驱动场景（&lt;base&gt;、&lt;base&gt;-l2、-l3、-l4）逐层各跑一遍，
     * 汇总人数/撤离/失能/完成时间/障碍数，供前端「全楼汇总」一键查看。
     * 这是逐层汇总（尚未做跨层同时仿真的人员耦合），每层结果独立、互不影响。
     */
    final class BuildingSummaryHandler implements HttpHandler {
        private final Object lock = new Object();

        @Override
        public void handle(HttpExchange ex) throws IOException {
            String q = ex.getRequestURI().getQuery();
            String base = queryParam(q, "base");
            if (base == null || base.isEmpty()) base = "teaching-building";
            if (base.endsWith(".json")) base = base.substring(0, base.length() - 5);
            if (!base.matches("[A-Za-z0-9_-]+")) {
                ObjectNode bad = mapper.createObjectNode();
                bad.put("ok", false).put("error", "invalid base");
                sendJson(ex, bad);
                return;
            }
            sendJson(ex, computeBuildingSummary(base));
        }

        /**
         * 跑四层独立仿真 + 宏观耦合估算 + 折展同场仿真，返回完整 summary。
         * V3-14：抽出为方法，供 {@code /buildingSummary} 与 {@code /llm/buildingReview} 复用同一份事实源。
         */
        ObjectNode computeBuildingSummary(String base) {
            ObjectNode resp = mapper.createObjectNode();
            synchronized (lock) {
                try {
                    Path runRoot = outRoot.resolve("_building")
                            .resolve(new java.text.SimpleDateFormat("yyyyMMdd-HHmmss").format(new java.util.Date()));
                    Files.createDirectories(runRoot);
                    ArrayNode floors = resp.putArray("floors");
                    int totAgents = 0;
                    int totEvac = 0;
                    int totInc = 0;
                    double maxEvacTime = -1.0;
                    double maxFinalTime = -1.0;
                    // V3-11：收集每层撤离事件（到达各出口的时间线）与出口宽度，供跨层楼梯排队估算
                    Map<Integer, Map<String, List<Double>>> floorEvac =
                            new LinkedHashMap<Integer, Map<String, List<Double>>>();
                    Map<Integer, Map<String, Double>> floorExitWidths =
                            new LinkedHashMap<Integer, Map<String, Double>>();
                    for (int n = 1; n <= 4; n++) {
                        String name = n == 1 ? base : base + "-l" + n;
                        Path src = scenariosDir.resolve(name + ".json");
                        if (!Files.exists(src)) continue;
                        ScenarioConfig cfg = new ConfigLoader().load(src);
                        Map<String, Double> wmap = new LinkedHashMap<String, Double>();
                        if (cfg.exits != null) {
                            for (ScenarioConfig.Exit e : cfg.exits) {
                                wmap.put(e.exitId, e.width);
                            }
                        }
                        floorExitWidths.put(n, wmap);
                        ObjectNode row = mapper.createObjectNode();
                        row.put("scenarioId", cfg.scenarioId);
                        row.put("storey", cfg.building != null && cfg.building.storey != null
                                ? String.valueOf(cfg.building.storey) : ("L" + n));
                        row.put("agents", cfg.agents.count);
                        row.put("obstacles", cfg.geometryPlan == null ? -1 : countPlanWalls(cfg.geometryPlan));
                        row.put("exits", cfg.exits == null ? 0 : cfg.exits.size());
                        try (SimContext ctx = com.masonfire.app.Bootstrap.create(cfg, runRoot, "bld-" + name)) {
                            RunManifest m = new SimEngine(ctx).run();
                            row.put("status", m.simulationStatus);
                            row.put("terminationReason", m.terminationReason);
                            row.put("finalStep", m.finalStep);
                            double finalTime = Math.round(m.finalTime * 100.0) / 100.0;
                            row.put("finalTime", finalTime);
                            if (finalTime > maxFinalTime) maxFinalTime = finalTime;
                            int ev = 0;
                            int inc = 0;
                            double evacTime = -1.0;
                            Path outJson = ctx.runDir.resolve("output.json");
                            if (Files.exists(outJson)) {
                                com.fasterxml.jackson.databind.JsonNode root =
                                        mapper.readTree(TextFiles.read(outJson, StandardCharsets.UTF_8));
                                com.fasterxml.jackson.databind.JsonNode metrics = root.path("metrics");
                                ev = countEvacuated(root.path("trajectory"));
                                com.fasterxml.jackson.databind.JsonNode et = metrics.path("evac_completion_time");
                                evacTime = et.isNull() || et.isMissingNode() ? -1.0 : et.asDouble();
                                inc = metrics.path("incapacitated_count").asInt();
                            }
                            row.put("evacuated", ev);
                            row.put("incapacitated", inc);
                            row.put("evacCompletionTime", evacTime);
                            // 读取 events.jsonl 中 agent_evacuated 的 exitId + time（真实到达时间线）
                            Map<String, List<Double>> evByExit = new LinkedHashMap<String, List<Double>>();
                            Path evFile = ctx.runDir.resolve("events.jsonl");
                            if (Files.exists(evFile)) {
                                for (String line : Files.readAllLines(evFile, StandardCharsets.UTF_8)) {
                                    if (line == null || line.trim().isEmpty()) continue;
                                    try {
                                        com.fasterxml.jackson.databind.JsonNode evt = mapper.readTree(line);
                                        if ("agent_evacuated".equals(evt.path("eventType").asText())) {
                                            String eid = evt.path("exitId").asText("");
                                            double et = evt.path("time").asDouble();
                                            List<Double> times = evByExit.get(eid);
                                            if (times == null) {
                                                times = new ArrayList<Double>();
                                                evByExit.put(eid, times);
                                            }
                                            times.add(et);
                                        }
                                    } catch (Exception ignore) {
                                        // 单行解析失败不影响汇总
                                    }
                                }
                            }
                            floorEvac.put(n, evByExit);
                            totAgents += cfg.agents.count;
                            totEvac += ev;
                            totInc += inc;
                            if (evacTime > maxEvacTime) maxEvacTime = evacTime;
                        }
                        floors.add(row);
                    }
                    if (floors.isEmpty()) {
                        resp.put("ok", false).put("error", "no scenarios found for " + base);
                    } else {
                        resp.put("ok", true).put("building", base);
                        ObjectNode totals = resp.putObject("totals");
                        totals.put("floors", floors.size());
                        totals.put("agents", totAgents);
                        totals.put("evacuated", totEvac);
                        totals.put("incapacitated", totInc);
                        totals.put("maxEvacCompletionTime", maxEvacTime);
                        totals.put("maxFinalTime", maxFinalTime);
                        ObjectNode coupled = computeCoupledEstimate(floorEvac, floorExitWidths, maxFinalTime);
                        if (coupled != null) {
                            resp.set("coupled", coupled);
                        }
                        // V3-12：折展全楼同场微观耦合仿真（若 <base>-all.json 存在则运行一次）
                        try {
                            ObjectNode linked = computeLinkedSimulation(base, runRoot);
                            if (linked != null) {
                                resp.set("linked", linked);
                            }
                        } catch (Exception le) {
                            ObjectNode leo = resp.putObject("linked");
                            leo.put("available", false).put("error", String.valueOf(le.getMessage()));
                        }
                    }
                } catch (Exception e) {
                    resp.removeAll();
                    resp.put("ok", false).put("error", String.valueOf(e.getMessage()));
                }
            }
            return resp;
        }
    }

    /**
     * V3-14：{@code GET/POST /llm/buildingReview?base=teaching-building} —— 全楼同场 AI 诊断（只读建议）。
     *
     * <p>GET 返回能力与最近一次诊断；POST 先调用 {@link BuildingSummaryHandler#computeBuildingSummary}
     * （四层独立 + 宏观耦合 + 折展同场），经 {@code BuildingReviewDigestBuilder} 压成紧凑摘要后交给 LLM，
     * 输出结构化 JSON 诊断（severity/summary/bottlenecks/recommendations/floorNotes）。不修改任何仿真状态。
     */
    final class BuildingReviewHandler implements HttpHandler {
        private final BuildingSummaryHandler summaryHandler;
        private final Object lock = new Object();
        private volatile ObjectNode last;
        private volatile String lastBase = "";
        private volatile long lastAtMs = 0L;

        BuildingReviewHandler(BuildingSummaryHandler summaryHandler) {
            this.summaryHandler = summaryHandler;
        }

        private String parseBase(HttpExchange ex, String body) {
            String base = queryParam(ex.getRequestURI().getQuery(), "base");
            if (base == null || base.isEmpty()) base = queryParam(ex.getRequestURI().getRawQuery(), "base");
            if ((base == null || base.isEmpty()) && body != null && !body.trim().isEmpty()) {
                try {
                    com.fasterxml.jackson.databind.JsonNode n = mapper.readTree(body);
                    base = n.path("base").asText("");
                } catch (Exception ignore) {
                    // 非法 body 退回默认楼栋
                }
            }
            if (base == null || base.isEmpty()) base = "teaching-building";
            if (base.endsWith(".json")) base = base.substring(0, base.length() - 5);
            return base;
        }

        @Override
        public void handle(HttpExchange ex) throws IOException {
            String method = ex.getRequestMethod();
            boolean post = "POST".equalsIgnoreCase(method);
            String body = null;
            if (post) {
                try {
                    body = new String(readAll(ex.getRequestBody()), StandardCharsets.UTF_8);
                } catch (Exception ignore) {
                    body = null;
                }
            }
            String base = parseBase(ex, body);
            ObjectNode resp = mapper.createObjectNode();
            if (!base.matches("[A-Za-z0-9_-]+")) {
                resp.put("ok", false).put("enabled", false).put("error", "invalid base");
                sendJson(ex, resp);
                return;
            }
            com.masonfire.llm.review.BuildingReviewService svc = buildingReview;
            boolean enabled = svc != null && svc.available();
            long now = System.currentTimeMillis();
            if (!post) {
                resp.put("ok", true).put("enabled", enabled).put("engineUnsupported", false)
                        .put("base", base);
                resp.put("hint", enabled
                        ? "将汇总四层独立仿真 + 宏观耦合估算 + 折展同一场景 140 帧回放（112 人）交给 LLM 做只读诊断；不会修改仿真。"
                        : "未配置 LLM：请在 config/llm.properties 写入硅基流动 apiKey 后重启服务（当前不发起任何模型调用）。");
                if (last != null) {
                    ObjectNode l = last.deepCopy();
                    l.put("at", lastAtMs);
                    resp.set("last", l);
                } else {
                    resp.putNull("last");
                }
                sendJson(ex, resp);
                return;
            }
            if (svc == null || !enabled) {
                resp.put("ok", false).put("enabled", false).put("status", "disabled").put("base", base)
                        .put("engineUnsupported", false)
                        .put("error", "LLM-001: 未配置 LLM（请在 config/llm.properties 中配置 apiKey）")
                        .put("hint", "未配置 LLM：请在 config/llm.properties 写入硅基流动 apiKey 后重启服务。");
                sendJson(ex, resp);
                return;
            }
            synchronized (lock) {
                try {
                    ObjectNode summary = summaryHandler.computeBuildingSummary(base);
                    if (!summary.path("ok").asBoolean(false)) {
                        resp.put("ok", false).put("enabled", true).put("status", "error").put("base", base)
                                .put("error", "整楼摘要不可用：" + summary.path("error").asText("unknown"))
                                .put("latencyMs", 0).put("attempts", 0);
                        sendJson(ex, resp);
                        return;
                    }
                    ObjectNode digest = com.masonfire.llm.review.BuildingReviewDigestBuilder.build(base, summary);
                    ObjectNode out = svc.analyze(base, digest);
                    out.set("digest", digest);
                    if (out.path("ok").asBoolean(false)) {
                        out.put("at", System.currentTimeMillis());
                        last = out.deepCopy();
                        lastBase = base;
                        lastAtMs = System.currentTimeMillis();
                    }
                    sendJson(ex, out);
                } catch (Exception e) {
                    resp.put("ok", false).put("enabled", true).put("status", "error").put("base", base)
                            .put("error", "全楼诊断执行失败：" + e.getMessage());
                    sendJson(ex, resp);
                }
            }
        }
    }

    /**
     * V3-15：{@code GET/POST /llm/debrief} —— 仿真复盘报告（只读）。
     *
     * <p>GET 返回能力、当前加载/运行状态与最近一次复盘；POST 汇总本次运行的最新 StateDigest、已收尾时的
     * {@code output.json} metrics、{@code interventions.jsonl} 与在线指挥状态，经 {@code DebriefDigestBuilder}
     * 压成紧凑事实摘要后交给 LLM，输出结构化复盘（verdict/summary/strengths/problems/recommendations/nextExperiments）。
     * 不推进、不修改任何仿真状态；未收尾时只生成阶段性复盘并显式标注。
     */
    final class DebriefHandler implements HttpHandler {
        private final Object lock = new Object();

        private com.fasterxml.jackson.databind.JsonNode readOutputRoot(Path runDir) {
            if (runDir == null) return null;
            try {
                Path p = runDir.resolve("output.json");
                if (!Files.isRegularFile(p)) return null;
                return mapper.readTree(p.toFile());
            } catch (Exception e) {
                return null;
            }
        }

        private java.util.List<String> readInterventions(Path runDir) {
            java.util.List<String> lines = new java.util.ArrayList<>();
            if (runDir == null) return lines;
            try {
                Path p = runDir.resolve("interventions.jsonl");
                if (Files.isRegularFile(p)) lines.addAll(Files.readAllLines(p, StandardCharsets.UTF_8));
            } catch (Exception ignore) {
                // 无记录或读失败按无干预处理
            }
            return lines;
        }

        @Override
        public void handle(HttpExchange ex) throws IOException {
            boolean post = "POST".equalsIgnoreCase(ex.getRequestMethod());
            if (post) {
                try {
                    readAll(ex.getRequestBody());
                } catch (Exception ignore) {
                    // 复盘请求体不使用；丢弃即可
                }
            }
            ObjectNode resp = mapper.createObjectNode();
            com.masonfire.llm.debrief.DebriefService svc = debrief;
            boolean enabled = svc != null && svc.available();
            SimController c = controller;
            SimContext cctx = c == null ? null : c.ctx;
            ScenarioConfig ccfg = c == null ? null : c.cfg;
            String currentScenario = ccfg == null || ccfg.scenarioId == null ? "" : ccfg.scenarioId;

            if (!post) {
                resp.put("ok", true).put("enabled", enabled).put("engineUnsupported", false)
                        .put("scenarioId", currentScenario);
                ObjectNode rs = resp.putObject("runStatus");
                if (cctx != null) {
                    rs.put("loaded", true);
                    rs.put("finalized", c.finalized);
                    rs.put("terminated", cctx.terminated);
                    rs.put("step", cctx.step);
                    rs.put("time", Math.round(cctx.time * 100.0) / 100.0);
                    String reason = c.manifestReason();
                    rs.put("terminationReason", reason == null ? "" : reason);
                } else {
                    rs.put("loaded", false);
                }
                resp.put("hint", enabled
                        ? "基于当前运行的最新局面、output.json 指标（收尾后）、干预记录与在线指挥状态生成只读复盘；未收尾时只做阶段性复盘，不会推进或修改仿真。"
                        : "未配置 LLM：请在 config/llm.properties 写入硅基流动 apiKey 后重启服务（当前不发起任何模型调用）。");
                ObjectNode l = lastDebrief;
                if (l != null) {
                    ObjectNode copy = l.deepCopy();
                    copy.put("at", lastDebriefAtMs);
                    resp.set("last", copy);
                } else {
                    resp.putNull("last");
                }
                sendJson(ex, resp);
                return;
            }

            if (svc == null || !enabled) {
                resp.put("ok", false).put("enabled", false).put("status", "disabled")
                        .put("engineUnsupported", false).put("scenarioId", currentScenario)
                        .put("error", "LLM-001: 未配置 LLM（请在 config/llm.properties 中配置 apiKey）")
                        .put("hint", "未配置 LLM：请在 config/llm.properties 写入硅基流动 apiKey 后重启服务。");
                sendJson(ex, resp);
                return;
            }
            synchronized (lock) {
                try {
                    c = controller;
                    cctx = c == null ? null : c.ctx;
                    ccfg = c == null ? null : c.cfg;
                    if (cctx == null || ccfg == null) {
                        resp.put("ok", false).put("enabled", true).put("status", "no-scenario")
                                .put("scenarioId", "").put("engineUnsupported", false)
                                .put("error", "尚未加载场景，无法生成复盘")
                                .put("latencyMs", 0).put("attempts", 0);
                        sendJson(ex, resp);
                        return;
                    }
                    String scenarioId = ccfg.scenarioId == null ? "" : ccfg.scenarioId;
                    ObjectNode runInfo = mapper.createObjectNode();
                    runInfo.put("scenarioId", scenarioId);
                    String moduleId = ccfg.agents == null || ccfg.agents.moduleId == null ? "" : ccfg.agents.moduleId;
                    runInfo.put("moduleId", moduleId);
                    runInfo.put("finalized", c.finalized);
                    runInfo.put("terminated", cctx.terminated);
                    runInfo.put("step", cctx.step);
                    runInfo.put("time", Math.round(cctx.time * 100.0) / 100.0);
                    String reason = c.manifestReason();
                    runInfo.put("terminationReason", reason == null ? "" : reason);

                    com.fasterxml.jackson.databind.JsonNode outputRoot = readOutputRoot(cctx.runDir);
                    if (outputRoot != null && outputRoot.path("runManifest").hasNonNull("seed")) {
                        runInfo.set("seed", outputRoot.path("runManifest").path("seed").deepCopy());
                    }
                    com.fasterxml.jackson.databind.JsonNode digestJson = null;
                    if (c.digestCollector != null) {
                        com.masonfire.llm.digest.StateDigest sd = c.digestCollector.latest();
                        if (sd != null) digestJson = sd.toJson();
                    }
                    com.fasterxml.jackson.databind.JsonNode commander = c.commander == null ? null : c.commander.statusJson();
                    java.util.List<String> ivLines = readInterventions(cctx.runDir);

                    ObjectNode digest = com.masonfire.llm.debrief.DebriefDigestBuilder.build(
                            runInfo, digestJson, outputRoot, commander, ivLines);
                    ObjectNode out = svc.analyze(scenarioId, digest);
                    out.set("digest", digest);
                    if (out.path("ok").asBoolean(false)) {
                        out.put("at", System.currentTimeMillis());
                        lastDebrief = out.deepCopy();
                        lastDebriefAtMs = System.currentTimeMillis();
                    }
                    sendJson(ex, out);
                } catch (Exception e) {
                    resp.put("ok", false).put("enabled", true).put("status", "error")
                            .put("error", "复盘生成失败：" + e.getMessage())
                            .put("latencyMs", 0).put("attempts", 0);
                    sendJson(ex, resp);
                }
            }
        }
    }

    /**
     * V3-13：平面图折展全楼数据。
     *
     * <p>返回 {@code <base>-all} 的静态折展平面（障碍行串、出口、楼层条带、楼梯井）以及同场仿真
     * 的逐秒轨迹帧（agents 元素为 {@code [x,y,state,originFloor]}，state: 0=在场,1=已撤离,2=失能）。
     * 结果按 base 缓存（场景文件变更需重启服务）。
     */
    final class BuildingAllPlanHandler implements HttpHandler {
        private final Object lock = new Object();
        private String cachedBase = "";
        private ObjectNode cached;

        @Override
        public void handle(HttpExchange ex) throws IOException {
            String q = ex.getRequestURI().getQuery();
            String base = queryParam(q, "base");
            if (base == null || base.isEmpty()) base = "teaching-building";
            if (base.endsWith(".json")) base = base.substring(0, base.length() - 5);
            ObjectNode resp;
            if (!base.matches("[A-Za-z0-9_-]+")) {
                resp = mapper.createObjectNode();
                resp.put("ok", false).put("error", "invalid base");
                sendJson(ex, resp);
                return;
            }
            synchronized (lock) {
                if (cached == null || !base.equals(cachedBase)) {
                    try {
                        cached = buildFoldedPlan(base);
                        cachedBase = base;
                    } catch (Exception e) {
                        resp = mapper.createObjectNode();
                        resp.put("ok", false).put("error", String.valueOf(e.getMessage()));
                        sendJson(ex, resp);
                        return;
                    }
                }
                resp = cached;
            }
            sendJson(ex, resp);
        }
    }

    private ObjectNode buildFoldedPlan(String base) throws Exception {
        Path src = scenariosDir.resolve(base + "-all.json");
        Path geoPath = scenariosDir.resolve(base + "-all.geometry.json");
        ObjectNode resp = mapper.createObjectNode();
        if (!Files.exists(src) || !Files.exists(geoPath)) {
            resp.put("ok", false).put("error", "折展全楼场景不存在：" + base + "-all.json / .geometry.json");
            return resp;
        }
        ScenarioConfig cfg = new ConfigLoader().load(src);
        com.fasterxml.jackson.databind.JsonNode geo =
                mapper.readTree(TextFiles.read(geoPath, StandardCharsets.UTF_8));
        int nx = geo.path("nx").asInt(cfg.grid.nx);
        int ny = geo.path("ny").asInt(cfg.grid.ny);
        double cellSizeM = geo.path("cellSizeM").asDouble(cfg.grid.cellSizeM);

        resp.put("ok", true);
        resp.put("base", base);
        resp.put("scenarioId", cfg.scenarioId);
        resp.put("nx", nx);
        resp.put("ny", ny);
        resp.put("cellSizeM", cellSizeM);
        resp.put("gridLabel", nx + "×" + ny + " @" + cellSizeM + "m");
        resp.put("folded", true);
        resp.put("agents", cfg.agents.count);
        int perFloor = cfg.agents.spawnCells != null && !cfg.agents.spawnCells.isEmpty()
                ? Math.max(1, cfg.agents.spawnCells.size() / 4) : Math.max(1, cfg.agents.count / 4);
        resp.put("perFloorAgents", perFloor);

        ArrayNode floors = resp.putArray("floors");
        com.fasterxml.jackson.databind.JsonNode layoutFloors = geo.path("foldedLayout").path("floors");
        if (layoutFloors.isArray() && layoutFloors.size() > 0) {
            for (com.fasterxml.jackson.databind.JsonNode fl : layoutFloors) {
                ObjectNode f = floors.addObject();
                f.put("floor", fl.path("floor").asInt(1));
                f.put("y0", fl.path("y0").asInt(0));
                f.put("y1", fl.path("y1").asInt(0));
            }
        } else {
            int band = ny / 4;
            for (int i = 1; i <= 4; i++) {
                ObjectNode f = floors.addObject();
                f.put("floor", i);
                f.put("y0", (i - 1) * band);
                f.put("y1", i * band);
            }
        }
        ArrayNode stairWells = resp.putArray("stairWells");
        com.fasterxml.jackson.databind.JsonNode layoutStairs = geo.path("foldedLayout").path("stairWells");
        if (layoutStairs.isArray() && layoutStairs.size() > 0) {
            for (com.fasterxml.jackson.databind.JsonNode sw : layoutStairs) {
                ObjectNode s = stairWells.addObject();
                s.put("x", sw.path("x").asInt(1));
                s.put("y", sw.path("y").asInt(0));
                s.put("w", sw.path("w").asInt(2));
                s.put("h", sw.path("h").asInt(ny));
                s.put("label", sw.path("label").asText("楼梯井"));
            }
        } else {
            ObjectNode s1 = stairWells.addObject();
            s1.put("x", 1).put("y", 0).put("w", 2).put("h", ny).put("label", "左侧楼梯井");
            ObjectNode s2 = stairWells.addObject();
            s2.put("x", nx - 4).put("y", 0).put("w", 2).put("h", ny).put("label", "右侧楼梯井");
        }
        resp.set("obstacles", geo.path("obstacles"));

        ArrayNode exits = resp.putArray("exits");
        for (com.fasterxml.jackson.databind.JsonNode e : geo.path("exits")) {
            com.fasterxml.jackson.databind.JsonNode cell = e.path("cells").path(0);
            ObjectNode xo = exits.addObject();
            xo.put("id", e.path("exitId").asText("exit"));
            xo.put("label", e.path("label").asText("出口"));
            xo.put("x", cell.path(0).asInt(0));
            xo.put("y", cell.path(1).asInt(0));
            xo.put("z", 0);
        }
        resp.put("description",
                "四层平面纵向折展为一张 59×124 网格，左右两条 2 格宽楼梯井贯通四层；112 人同场经楼梯井下到首层、共用 4 个外门，拥堵与排队由内核真实涌现");
        resp.put("boundaries",
                "已关闭火源/烟气与出口评分拥堵重选（fireSources=[]、smoke=none、crowdWeight=0），仅验证楼梯/出口流量耦合；楼层被折展到 2D，非真 3D 网格");

        Path runRoot = outRoot.resolve("_building")
                .resolve("folded-plan-" + new java.text.SimpleDateFormat("yyyyMMdd-HHmmss").format(new java.util.Date())
                        + "-" + System.nanoTime() % 100000);
        try (SimContext ctx = com.masonfire.app.Bootstrap.create(cfg, runRoot, "folded-plan-" + cfg.scenarioId)) {
            RunManifest m = new SimEngine(ctx).run();
            resp.put("finalStep", m.finalStep);
            resp.put("finalTime", round2(m.finalTime));
            Path outJson = ctx.runDir.resolve("output.json");
            com.fasterxml.jackson.databind.JsonNode root =
                    mapper.readTree(TextFiles.read(outJson, StandardCharsets.UTF_8));
            com.fasterxml.jackson.databind.JsonNode metrics = root.path("metrics");
            int ev = countEvacuated(root.path("trajectory"));
            double evacTime = metrics.path("evac_completion_time").isNumber()
                    ? metrics.path("evac_completion_time").asDouble() : -1.0;
            resp.put("evacuated", ev);
            resp.put("incapacitated", metrics.path("incapacitated_count").asInt());
            resp.put("evacCompletionTime", round2(evacTime));

            java.util.TreeMap<Integer, ObjectNode> byStep = new java.util.TreeMap<Integer, ObjectNode>();
            for (com.fasterxml.jackson.databind.JsonNode row : root.path("trajectory")) {
                int step = row.path("step").asInt(0);
                ObjectNode fr = byStep.get(step);
                if (fr == null) {
                    fr = mapper.createObjectNode();
                    fr.put("step", step);
                    fr.put("t", round2(row.path("time").asDouble(0.0)));
                    fr.putArray("agents");
                    byStep.put(step, fr);
                }
                com.fasterxml.jackson.databind.JsonNode cell = row.path("cell");
                int x = cell.path(0).asInt(-1);
                int y = cell.path(1).asInt(-1);
                if (x < 0 || y < 0) continue;
                String state = row.path("state").asText("");
                int sc = "evacuated".equals(state) ? 1 : ("incapacitated".equals(state) ? 2 : 0);
                String aid = row.path("agentId").asText("");
                int idx = -1;
                try {
                    idx = Integer.parseInt(aid.replaceAll("[^0-9]", ""));
                } catch (Exception ignore) {
                    // 非 agent-NNNN 格式归入 F1
                }
                int floor = idx >= 0 ? Math.min(4, idx / perFloor + 1) : 1;
                ArrayNode ag = (ArrayNode) fr.get("agents");
                ArrayNode a = ag.addArray();
                a.add(x);
                a.add(y);
                a.add(sc);
                a.add(floor);
            }
            ArrayNode frames = resp.putArray("frames");
            for (ObjectNode fr : byStep.values()) {
                int active = 0;
                int fevac = 0;
                int finc = 0;
                for (com.fasterxml.jackson.databind.JsonNode a : fr.path("agents")) {
                    int sc = a.path(2).asInt(0);
                    if (sc == 1) fevac++;
                    else if (sc == 2) finc++;
                    else active++;
                }
                fr.put("active", active);
                fr.put("evacuated", fevac);
                fr.put("incapacitated", finc);
                frames.add(fr);
            }
            resp.put("frameCount", frames.size());
        }
        return resp;
    }

    /**
     * V3-11：跨层楼梯/出口宏观耦合估算。
     *
     * <p>输入是逐层微观仿真得到的真实撤离时间线（events.jsonl 的 exitId + time）：
     * 上层人员到达本层楼梯口后，按「每层下行延迟 {@code STAIR_DELAY_SEC} + 楼梯宽度×比流量容量」排队，
     * 逐层向下传递（F4→F3→F2→F1），汇入首层两侧出口（左侧楼梯口→左侧出口、右侧→右侧出口，加步行时间），
     * 与首层本地撤离者共用出口服务率，得到全楼撤离完成时间估算。
     *
     * <p><b>边界</b>：这是基于到达时间线的宏观流量/排队估算，不是四层人员同场、带个体避烟/拥堵交互的微观耦合。
     */
    private static final double STAIR_DELAY_SEC = 8.0;
    private static final double GROUND_WALK_SEC = 8.0;
    private static final double SPECIFIC_FLOW_DEFAULT = 1.3;

    private ObjectNode computeCoupledEstimate(Map<Integer, Map<String, List<Double>>> ev,
                                             Map<Integer, Map<String, Double>> widths,
                                             double maxFinalTime) {
        if (!ev.containsKey(1) || !ev.containsKey(2)) return null;
        Map<String, Double> f1Widths = widths.get(1);
        if (f1Widths == null || f1Widths.isEmpty()) return null;
        double stairMaxWait = 0.0;
        double lastA = 0.0;
        double lastB = 0.0;
        List<Double> stairAAtF1 = new ArrayList<Double>();
        List<Double> stairBAtF1 = new ArrayList<Double>();
        for (String stair : new String[]{"exit-stair-a", "exit-stair-b"}) {
            List<Double> incoming = new ArrayList<Double>();
            List<Double> result = new ArrayList<Double>();
            // 从顶层往下逐层：本层楼梯口到达者 + 上层下行到达者，共用该层楼梯通行能力
            for (int f = 4; f >= 2; f--) {
                Map<String, Double> wm = widths.get(f);
                Double w = wm == null ? null : wm.get(stair);
                double sw = w != null && w > 0 ? w : 1.6;
                List<Double> arrivals = new ArrayList<Double>(incoming);
                Map<String, List<Double>> em = ev.get(f);
                List<Double> locals = em == null ? null : em.get(stair);
                if (locals != null) arrivals.addAll(locals);
                if (arrivals.isEmpty()) {
                    incoming = new ArrayList<Double>();
                    result = incoming;
                    continue;
                }
                Collections.sort(arrivals);
                double cap = Math.max(0.1, sw * SPECIFIC_FLOW_DEFAULT);
                double avail = 0.0;
                List<Double> down = new ArrayList<Double>(arrivals.size());
                for (double t : arrivals) {
                    double start = Math.max(t, avail);
                    stairMaxWait = Math.max(stairMaxWait, start - t);
                    double depart = start + 1.0 / cap;
                    avail = depart;
                    down.add(depart + STAIR_DELAY_SEC);
                }
                incoming = down;
                result = down;
            }
            if ("exit-stair-a".equals(stair)) {
                stairAAtF1 = result;
                if (!result.isEmpty()) lastA = result.get(result.size() - 1);
            } else {
                stairBAtF1 = result;
                if (!result.isEmpty()) lastB = result.get(result.size() - 1);
            }
        }
        // 首层出口：本地撤离时间线 + 上层到达后步行到最近侧出口（A→左侧出口，B→右侧出口）
        Map<String, List<Double>> exitArrivals = new LinkedHashMap<String, List<Double>>();
        for (String exitId : f1Widths.keySet()) exitArrivals.put(exitId, new ArrayList<Double>());
        String fallbackExit = f1Widths.keySet().iterator().next();
        Map<String, List<Double>> f1Ev = ev.get(1);
        if (f1Ev != null) {
            for (Map.Entry<String, List<Double>> en : f1Ev.entrySet()) {
                List<Double> target = exitArrivals.get(en.getKey());
                if (target == null) target = exitArrivals.get(fallbackExit);
                target.addAll(en.getValue());
            }
        }
        String targetA = f1Widths.containsKey("exit-left") ? "exit-left" : fallbackExit;
        String targetB = f1Widths.containsKey("exit-right") ? "exit-right" : fallbackExit;
        for (double t : stairAAtF1) exitArrivals.get(targetA).add(t + GROUND_WALK_SEC);
        for (double t : stairBAtF1) exitArrivals.get(targetB).add(t + GROUND_WALK_SEC);
        int evacCons = 0;
        double exitMaxWait = 0.0;
        double estimated = 0.0;
        for (Map.Entry<String, List<Double>> en : exitArrivals.entrySet()) {
            List<Double> arr = en.getValue();
            if (arr.isEmpty()) continue;
            Collections.sort(arr);
            evacCons += arr.size();
            double w = f1Widths.get(en.getKey()) == null ? 1.6 : f1Widths.get(en.getKey());
            if (w <= 0) w = 1.6;
            double cap = Math.max(0.1, w * SPECIFIC_FLOW_DEFAULT);
            double avail = 0.0;
            for (double t : arr) {
                double start = Math.max(t, avail);
                exitMaxWait = Math.max(exitMaxWait, start - t);
                double depart = start + 1.0 / cap;
                avail = depart;
            }
            if (avail > estimated) estimated = avail;
        }
        ObjectNode c = mapper.createObjectNode();
        c.put("model", "macro-stair-exit-queue-v1");
        c.put("stairDelaySeconds", STAIR_DELAY_SEC);
        c.put("stairCapacityPerSec", round2(1.6 * SPECIFIC_FLOW_DEFAULT));
        c.put("groundWalkSeconds", GROUND_WALK_SEC);
        c.put("evacueesConsidered", evacCons);
        c.put("stairMaxWaitSeconds", round2(stairMaxWait));
        c.put("groundExitMaxWaitSeconds", round2(exitMaxWait));
        c.put("stairALastArrivalF1", round2(lastA));
        c.put("stairBLastArrivalF1", round2(lastB));
        c.put("estimatedBuildingEvacTime", round2(estimated));
        c.put("independentMaxFinalTime", round2(maxFinalTime));
        c.put("addedSeconds", round2(estimated - maxFinalTime));
        c.put("note", "基于逐层微观仿真的到达时间线，按楼梯下行延迟+容量排队与首层出口容量宏观耦合估算；非四层人员同场微观仿真");
        return c;
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    private int countPlanWalls(com.masonfire.bim.BlenderPlan plan) {
        int walls = 0;
        if (plan.obstacles != null) {
            for (String row : plan.obstacles) {
                if (row == null) continue;
                for (int i = 0; i < row.length(); i++) {
                    if (row.charAt(i) == '1') walls++;
                }
            }
        }
        return walls;
    }

    /**
     * V3-12：折展全楼同场微观耦合仿真。
     *
     * <p>读取 {@code <base>-all.json}（由 {@code web/scripts/glb-floor-all.mjs} 生成）：
     * 四层 51×31 平面纵向折展进一张 59×124 网格（每格 0.5 m），左右两条 2 格宽楼梯井贯通四层，
     * 112 名人员同场、经楼梯井下到首层并共用 4 个外门；内核不改，仍用现有 Grid2D / SimEngine。
     *
     * <p><b>边界</b>：折展场景显式关闭火源、烟气与出口评分中的拥堵重选（{@code fireSources=[]}、
     * {@code smoke=none}、{@code crowdWeight=0}），用于验证楼梯/出口流量耦合；竖直楼层被展开到 2D、
     * 楼梯井是 2 格宽竖直通道，不是真 3D 网格；含烟火的全楼仿真仍未实现。
     */
    private ObjectNode computeLinkedSimulation(String base, Path runRoot) throws Exception {
        Path src = scenariosDir.resolve(base + "-all.json");
        if (!Files.exists(src)) return null;
        ScenarioConfig cfg = new ConfigLoader().load(src);
        ObjectNode obj = mapper.createObjectNode();
        obj.put("available", true);
        obj.put("model", "folded-whole-building-single-grid-v1");
        obj.put("scenarioId", cfg.scenarioId);
        obj.put("grid", cfg.grid.nx + "x" + cfg.grid.ny + "@" + cfg.grid.cellSizeM + "m");
        obj.put("agents", cfg.agents.count);
        obj.put("exits", cfg.exits == null ? 0 : cfg.exits.size());
        obj.put("description",
                "四层平面纵向折展为一张 59×124 网格，左右两条 2 格宽楼梯井贯通四层；112 人同场经楼梯井下到首层、共用 4 个外门，拥堵与排队由内核真实涌现");
        obj.put("boundaries",
                "已关闭火源/烟气与出口评分拥堵重选（fireSources=[]、smoke=none、crowdWeight=0），仅验证楼梯/出口流量耦合；楼层被折展到 2D，非真 3D 网格");
        try (SimContext ctx = com.masonfire.app.Bootstrap.create(cfg, runRoot, "linked-" + cfg.scenarioId)) {
            RunManifest m = new SimEngine(ctx).run();
            obj.put("status", m.simulationStatus);
            obj.put("terminationReason", m.terminationReason);
            obj.put("finalStep", m.finalStep);
            obj.put("finalTime", round2(m.finalTime));
            int ev = 0;
            int inc = 0;
            double evacTime = -1.0;
            Path outJson = ctx.runDir.resolve("output.json");
            if (Files.exists(outJson)) {
                com.fasterxml.jackson.databind.JsonNode root =
                        mapper.readTree(TextFiles.read(outJson, StandardCharsets.UTF_8));
                com.fasterxml.jackson.databind.JsonNode metrics = root.path("metrics");
                ev = countEvacuated(root.path("trajectory"));
                com.fasterxml.jackson.databind.JsonNode et = metrics.path("evac_completion_time");
                evacTime = et.isNull() || et.isMissingNode() ? -1.0 : et.asDouble();
                inc = metrics.path("incapacitated_count").asInt();
            }
            obj.put("evacuated", ev);
            obj.put("incapacitated", inc);
            obj.put("evacCompletionTime", round2(evacTime));

            // 按出生楼层统计（spawnCells 顺序为 F1..F4，每层等量），证明上层人员确实经楼梯井撤到首层
            int perFloor = cfg.agents.spawnCells != null && !cfg.agents.spawnCells.isEmpty()
                    ? cfg.agents.spawnCells.size() / 4 : Math.max(1, cfg.agents.count / 4);
            int[] floorEvac = new int[5];
            double[] floorFirst = new double[5];
            double[] floorLast = new double[5];
            java.util.Arrays.fill(floorFirst, -1.0);
            java.util.Arrays.fill(floorLast, -1.0);
            ObjectNode exitCounts = mapper.createObjectNode();
            Path evFile = ctx.runDir.resolve("events.jsonl");
            if (Files.exists(evFile)) {
                for (String line : Files.readAllLines(evFile, StandardCharsets.UTF_8)) {
                    if (line == null || line.trim().isEmpty()) continue;
                    try {
                        com.fasterxml.jackson.databind.JsonNode evt = mapper.readTree(line);
                        if (!"agent_evacuated".equals(evt.path("eventType").asText())) continue;
                        String eid = evt.path("exitId").asText("");
                        double et = evt.path("time").asDouble();
                        exitCounts.put(eid, exitCounts.path(eid).asInt(0) + 1);
                        String aid = evt.path("agentId").asText("");
                        int idx = -1;
                        try {
                            idx = Integer.parseInt(aid.replaceAll("[^0-9]", ""));
                        } catch (Exception ignore) {
                            // 非 agent-NNNN 格式不参与分层统计
                        }
                        if (idx >= 0 && idx < cfg.agents.count) {
                            int fl = Math.min(4, idx / perFloor + 1);
                            floorEvac[fl]++;
                            if (floorFirst[fl] < 0 || et < floorFirst[fl]) floorFirst[fl] = et;
                            if (et > floorLast[fl]) floorLast[fl] = et;
                        }
                    } catch (Exception ignore) {
                        // 单行解析失败不影响汇总
                    }
                }
            }
            ArrayNode byFloor = obj.putArray("bySourceFloor");
            for (int fl = 1; fl <= 4; fl++) {
                int start = (fl - 1) * perFloor;
                int cnt = Math.min(perFloor, Math.max(0, cfg.agents.count - start));
                ObjectNode fo = byFloor.addObject();
                fo.put("floor", fl);
                fo.put("agents", cnt);
                fo.put("evacuated", floorEvac[fl]);
                fo.put("firstEvacTime", floorFirst[fl] < 0 ? -1.0 : round2(floorFirst[fl]));
                fo.put("lastEvacTime", floorLast[fl] < 0 ? -1.0 : round2(floorLast[fl]));
            }
            obj.set("exitCounts", exitCounts);
        }
        return obj;
    }

    /**
     * 跑一个模块变体，把 output.json 里的关键指标压成一行（{@code /compare} 与 {@code /compareMatrix} 共用）。
     *
     * @param src      源场景
     * @param module   智能体模块 id
     * @param seedText 种子覆写（null/空表示沿用场景自带的 seed）
     * @param runRoot  两次运行共享的输出根
     */
    private ObjectNode runModuleVariant(Path src, String module, String seedText, Path runRoot) throws Exception {
        Path variant = materializeVariant(src, module);
        if (seedText != null && !seedText.isEmpty()) {
            ObjectNode cfg = (ObjectNode) mapper.readTree(TextFiles.read(variant, StandardCharsets.UTF_8));
            cfg.with("agents").put("seed", Long.parseLong(seedText));
            variant = runRoot.resolve(variant.getFileName().toString().replace(".json", "--seed" + seedText + ".json"));
            TextFiles.write(variant, mapper.writerWithDefaultPrettyPrinter().writeValueAsString(cfg),
                    StandardCharsets.UTF_8);
        }
        ScenarioConfig cfg = new ConfigLoader().load(variant);
        ObjectNode row = mapper.createObjectNode();
        row.put("module", module);
        if (seedText != null && !seedText.isEmpty()) {
            row.put("seed", Long.parseLong(seedText));
        }
        try (SimContext ctx = com.masonfire.app.Bootstrap.create(cfg, runRoot, "cmp-" + module + (seedText == null ? "" : "-s" + seedText))) {
            RunManifest m = new SimEngine(ctx).run();
            row.put("status", m.simulationStatus);
            row.put("finalStep", m.finalStep);
            Path outJson = ctx.runDir.resolve("output.json");
            if (Files.exists(outJson)) {
                com.fasterxml.jackson.databind.JsonNode root =
                        mapper.readTree(TextFiles.read(outJson, StandardCharsets.UTF_8));
                com.fasterxml.jackson.databind.JsonNode metrics = root.path("metrics");
                row.put("evacuated", countEvacuated(root.path("trajectory")));
                com.fasterxml.jackson.databind.JsonNode evac = metrics.path("evac_completion_time");
                row.put("evacCompletionTime", evac.isNull() || evac.isMissingNode() ? -1.0 : evac.asDouble());
                row.put("incomplete", metrics.path("incomplete").asBoolean());
                row.put("incapacitated", metrics.path("incapacitated_count").asInt());
                double sum = 0;
                int n = 0;
                for (com.fasterxml.jackson.databind.JsonNode v : metrics.path("reroute_count")) {
                    sum += v.asDouble();
                    n++;
                }
                row.put("rerouteAvg", n == 0 ? 0.0 : Math.round(sum / n * 100.0) / 100.0);
            }
        }
        return row;
    }

    /** 轨迹是一行一个 agent 帧：取末帧 {@code state=evacuated} 的帧数（{@code exit_flow} 是速率，不能用）。 */
    private int countEvacuated(com.fasterxml.jackson.databind.JsonNode trajectory) {
        com.fasterxml.jackson.databind.JsonNode arr = trajectory.isArray() ? trajectory : mapper.createArrayNode();
        long last = -1;
        for (com.fasterxml.jackson.databind.JsonNode f : arr) {
            last = Math.max(last, f.path("step").asLong());
        }
        int c = 0;
        for (com.fasterxml.jackson.databind.JsonNode f : arr) {
            if (f.path("step").asLong() == last && "evacuated".equals(f.path("state").asText())) {
                c++;
            }
        }
        return c;
    }

    /** 已注册的智能体模块清单：供前端做「同场景换模块」对照实验。 */
    final class ModulesHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange ex) throws IOException {
            ObjectNode root = mapper.createObjectNode();
            ArrayNode arr = root.putArray("modules");
            for (String id : AgentModuleRegistry.ids()) {
                ObjectNode o = arr.addObject();
                o.put("id", id);
                o.put("version", nonNull(AgentModuleRegistry.versionOf(id)));
            }
            root.put("current", controller.ctx != null ? controller.ctx.agentModule.id() : "");
            root.put("exitFlowEnabled",
                    Boolean.parseBoolean(System.getProperty("mason.exitflow.enabled", "true")));
            sendJson(ex, root);
        }
    }

    /**
     * 「应用参数并重载」用的协同模块参数：{@code coordDiscover|coordShare|coordTrust}。
     *
     * <p>写成系统属性，由 {@code CoordinatedAgentModule#init} 在加载期读取——所以改完必须重新 load
     * 才生效，这正好符合「应用并重载」这个动作语义。非法值直接返回错误串，不写半套参数。
     *
     * @return null 表示参数合法（或未提供）；非 null 为给前端的错误说明
     */
    private String applyCoordinatedParams(String q) {
        String d = queryParam(q, "coordDiscover");
        String s = queryParam(q, "coordShare");
        String t = queryParam(q, "coordTrust");
        if ((d == null || d.isEmpty()) && (s == null || s.isEmpty()) && (t == null || t.isEmpty())) {
            return null;
        }
        try {
            if (d != null && !d.isEmpty()) {
                int v = Integer.parseInt(d.trim());
                if (v < 1 || v > 64) {
                    return "coordDiscover 超出范围 1..64";
                }
                System.setProperty("mason.coordinated.discoverCells", String.valueOf(v));
            }
            if (s != null && !s.isEmpty()) {
                int v = Integer.parseInt(s.trim());
                if (v < 0 || v > 32) {
                    return "coordShare 超出范围 0..32";
                }
                System.setProperty("mason.coordinated.shareRadius", String.valueOf(v));
            }
            if (t != null && !t.isEmpty()) {
                double v = Double.parseDouble(t.trim());
                if (!(v >= 0.0 && v <= 2.0)) {
                    return "coordTrust 超出范围 0..2";
                }
                System.setProperty("mason.coordinated.trustMargin", String.valueOf(v));
            }
        } catch (NumberFormatException e) {
            return "协同参数必须是数字";
        }
        return null;
    }

    /**
     * 把场景复制成一份变体配置：只在 {@code agents.moduleId/moduleVersion} 上做替换，
     * 其余字段逐字保留，用于「同一场景、不同模块」的对照实验。
     *
     * @param scenario 源场景
     * @param moduleId 目标模块 id；空表示不改
     * @return 变体文件路径；moduleId 为空时返回源文件
     */
    private Path materializeVariant(Path scenario, String moduleId) throws IOException {
        if (moduleId == null || moduleId.isEmpty()) {
            return scenario;
        }
        String version = AgentModuleRegistry.versionOf(moduleId);
        if (version == null) {
            throw new IOException("unknown module: " + moduleId);
        }
        ObjectNode cfg = (ObjectNode) mapper.readTree(TextFiles.read(scenario, StandardCharsets.UTF_8));
        ObjectNode agents = cfg.with("agents");
        agents.put("moduleId", moduleId);
        agents.put("moduleVersion", version);
        Path dir = outRoot.resolve("_variants");
        Files.createDirectories(dir);
        Path dst = dir.resolve(scenario.getFileName().toString().replace(".json", "") + "--" + moduleId + ".json");
        TextFiles.write(dst, mapper.writerWithDefaultPrettyPrinter().writeValueAsString(cfg),
                StandardCharsets.UTF_8);
        return dst;
    }

    final class ComponentsHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange ex) throws IOException {
            ObjectNode root = mapper.createObjectNode();
            root.put("ok", true);
            ObjectNode current = root.putObject("current");
            if (controller.ctx != null) {
                current.put("agents", controller.ctx.agentModule.id());
                current.put("agentsVersion", controller.ctx.agentModule.version());
                // V1.1：模块自述（协同模块给三个可调参数 + 知识传播统计；其它模块为空表）
                java.util.Map<String, Object> info = controller.ctx.agentModule.moduleInfo();
                if (info != null && !info.isEmpty()) {
                    current.set("moduleInfo", mapper.valueToTree(info));
                }
                current.put("fire", controller.ctx.fire.id());
                current.put("fireVersion", controller.ctx.fire.version());
                current.put("smoke", controller.ctx.smoke.id());
                current.put("smokeVersion", controller.ctx.smoke.version());
            }
            String envId = controller.activeEnvId();
            current.put("environment", envId);
            current.put("environmentVersion", nonNull(EnvironmentRegistry.versionOf(envId)));
            String sig = controller.componentSignature();
            // 面板展示用「实际生效构件」；configHash 用的原始签名单独保留，便于排查。
            root.put("selection", sig.replace(";env=-", ";env=" + envId));
            root.put("configSignature", sig);
            if (controller.cfg != null) {
                ArrayNode curFac = current.putArray("facilities");
                for (ScenarioConfig.Facility f : controller.cfg.facilities) {
                    ObjectNode n = curFac.addObject();
                    n.put("facilityId", f.facilityId);
                    n.put("type", f.type);
                }
            }

            ObjectNode options = root.putObject("options");
            ArrayNode agents = options.putArray("agents");
            for (String id : AgentModuleRegistry.ids()) {
                ObjectNode n = agents.addObject();
                n.put("id", id);
                String v = AgentModuleRegistry.versionOf(id);
                n.put("version", v == null ? "" : v);
            }
            ArrayNode fires = options.putArray("fire");
            for (String id : FireModelRegistry.ids()) {
                ObjectNode n = fires.addObject();
                n.put("id", id);
                n.put("version", nonNull(FireModelRegistry.versionOf(id)));
                ArrayNode req = n.putArray("requires");
                for (String r : FireModelRegistry.requiresOf(id)) {
                    req.add(r);
                }
            }
            ArrayNode smokes = options.putArray("smoke");
            for (String id : SmokeModelRegistry.ids()) {
                ObjectNode n = smokes.addObject();
                n.put("id", id);
                n.put("version", nonNull(SmokeModelRegistry.versionOf(id)));
                ArrayNode req = n.putArray("requires");
                for (String r : SmokeModelRegistry.requiresOf(id)) {
                    req.add(r);
                }
            }
            // 阶段 2：环境构件与 fire/smoke/agents 并列；渲染器清单也由服务端统一给出，
            // 前端不在代码里硬编码三个 id。
            ArrayNode envs = options.putArray("environment");
            for (String id : EnvironmentRegistry.ids()) {
                ObjectNode n = envs.addObject();
                n.put("id", id);
                n.put("version", nonNull(EnvironmentRegistry.versionOf(id)));
                n.put("description", EnvironmentRegistry.descriptionOf(id));
                ArrayNode req = n.putArray("requires");
                for (String r : EnvironmentRegistry.requiresOf(id)) {
                    req.add(r);
                }
            }
            ArrayNode envRenderers = options.putArray("environmentRenderers");
            addRenderer(envRenderers, "bim-glb", "BIM glTF 真实模型", "读取 building.glb，视觉保真最高");
            addRenderer(envRenderers, "procedural", "Java 程序化几何", "用契约 solids 拼 BufferGeometry，可复现");
            addRenderer(envRenderers, "grid2d", "俯视调试网格", "只画 obstacles / exits，便于对齐排错");
            addRenderer(envRenderers, "blender-glb", "Blender 外观模型", "读取 /models/three_story_building.glb，失败自动回退程序化几何");
            addRenderer(envRenderers, "teaching-glb", "Blender 教学楼（精细）", "读取 /models/teaching_building.glb（含内墙/楼梯/出口分组），按 C 剖切隐藏外壳");

            ArrayNode facs = options.putArray("facilities");
            for (FacilityType t : FacilityType.values()) {
                ObjectNode n = facs.addObject();
                n.put("id", t.configName());
                n.put("effectType", t.effectType());
                n.put("unit", t.expectedUnit() == null ? "" : t.expectedUnit());
            }
            // 智能体模块的可勾选参数：由模块 optionSpecs() 自述，前端据此动态渲染，不再硬编码。
            ArrayNode agentOpts = options.putArray("agentOptions");
            for (String mid : AgentModuleRegistry.ids()) {
                for (AgentOptionSpec s : AgentModuleRegistry.optionSpecsOf(mid)) {
                    addAgentOpt(agentOpts, mid, s);
                }
            }
            ObjectNode activeOpts = root.putObject("agentOptionsActive");
            for (java.util.Map.Entry<String, String> en : controller.pendingAgentOptions.entrySet()) {
                activeOpts.put(en.getKey(), en.getValue());
            }
            // 运行期热改层：与「启动时配置」分开，面板据此显示「运行期覆盖」
            ObjectNode hotOpts = root.putObject("agentOptionsHot");
            for (java.util.Map.Entry<String, String> en : controller.hotAgentOptions.entrySet()) {
                hotOpts.put(en.getKey(), en.getValue());
            }
            root.put("facilitiesEditable", false);
            root.put("restartRequired", true);
            root.put("environmentReadOnly", true);
            root.put("note", "切换烟火/智能体构件会重建仿真、状态清零；环境构件是只读视图，切换保留仿真状态");
            sendJson(ex, root);
        }

        private void addRenderer(ArrayNode arr, String id, String label, String note) {
            ObjectNode n = arr.addObject();
            n.put("id", id);
            n.put("label", label);
            n.put("description", note);
        }

        private void addAgentOpt(ArrayNode arr, String module, AgentOptionSpec s) {
            ObjectNode n = arr.addObject();
            n.put("module", module);
            n.put("key", s.key());
            n.put("type", s.type());
            n.put("default", s.dflt());
            n.put("label", s.label());
            n.put("min", s.min());
            n.put("max", s.max());
            n.put("unit", s.unit());
            n.put("help", s.help());
            n.put("hot", s.hot());
            if (AgentOptionSpec.ENUM.equals(s.type()) || AgentOptionSpec.LAYER.equals(s.type())) {
                ArrayNode vals = n.putArray("values");
                for (String v : s.optionValues()) {
                    vals.add(v);
                }
                // 多选型额外下发显示名（id=显示名），前端渲染成一组复选框
                if (AgentOptionSpec.LAYER.equals(s.type())) {
                    ArrayNode labels = n.putArray("valueLabels");
                    for (String v : s.optionLabels()) {
                        labels.add(v);
                    }
                }
            }
        }
    }

    /**
     * POST /reconfigure：按面板选择重建引擎。
     *
     * <p>body: {@code {"agents":"default","fire":"simplified-fire-v1","smoke":"simplified-v1"}}，
     * 缺省字段表示沿用当前选择。
     *
     * <p>失败（MOD-001 未知构件 / MOD-002 版本不符 / MOD-003 依赖缺失）时**不替换引擎**，
     * 返回 {@code code} 供前端精确提示，旧仿真继续可用。
     */
    final class ReconfigureHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange ex) throws IOException {
            ObjectNode resp = mapper.createObjectNode();
            if (!"POST".equals(ex.getRequestMethod())) {
                resp.put("ok", false).put("error", "POST required");
                sendJson(ex, resp);
                return;
            }
            if (controller.configPath == null) {
                resp.put("ok", false).put("error", "尚未加载场景，无法重建");
                sendJson(ex, resp);
                return;
            }
            String body = new String(readAll(ex.getRequestBody()), StandardCharsets.UTF_8);
            String agents;
            String fire;
            String smoke;
            String env;
            boolean hot = false;
            java.util.Map<String, String> opts = new java.util.LinkedHashMap<String, String>();
            try {
                com.fasterxml.jackson.databind.JsonNode req = body.trim().isEmpty()
                        ? mapper.createObjectNode() : mapper.readTree(body);
                agents = textOf(req, "agents");
                fire = textOf(req, "fire");
                smoke = textOf(req, "smoke");
                env = textOf(req, "env");
                hot = req.path("hot").asBoolean(false);
                com.fasterxml.jackson.databind.JsonNode optsNode = req.get("opts");
                if (optsNode != null && optsNode.isObject()) {
                    java.util.Iterator<java.util.Map.Entry<String, com.fasterxml.jackson.databind.JsonNode>> it =
                            optsNode.fields();
                    while (it.hasNext()) {
                        java.util.Map.Entry<String, com.fasterxml.jackson.databind.JsonNode> en = it.next();
                        // 只接受 mason.* 命名空间：防止面板随意往模块里塞任意键
                        if (en.getKey() != null && en.getKey().startsWith("mason.")
                                && en.getValue() != null && !en.getValue().isNull()) {
                            opts.put(en.getKey(), en.getValue().asText());
                        }
                    }
                }
            } catch (Exception e) {
                resp.put("ok", false).put("error", "JSON 解析失败: " + e.getMessage());
                sendJson(ex, resp);
                return;
            }
            // 面板参数校验：按目标模块 optionSpecs() 的类型与范围判定，越界直接拒绝（CFG-009）。
            // 未声明的键不阻断（-D 仍可用），但会在响应里回报，避免"看着改了其实没生效"。
            if (!opts.isEmpty()) {
                String targetModule = agents != null ? agents
                        : (controller.ctx != null && controller.ctx.agentModule != null
                        ? controller.ctx.agentModule.id() : AgentModuleRegistry.DEFAULT_ID);
                java.util.Map<String, AgentOptionSpec> idx = AgentModuleRegistry.optionSpecIndex(targetModule);
                java.util.List<String> ignored = new java.util.ArrayList<String>();
                // 未声明的键直接丢弃，不写进 pendingAgentOptions：否则它会进 configHash 签名，
                // 产生"参数没生效但 run 目录变了"的脏记录。
                java.util.Iterator<java.util.Map.Entry<String, String>> oit = opts.entrySet().iterator();
                while (oit.hasNext()) {
                    java.util.Map.Entry<String, String> en = oit.next();
                    AgentOptionSpec spec = idx.get(en.getKey());
                    if (spec == null) {
                        ignored.add(en.getKey());
                        oit.remove();
                        continue;
                    }
                    try {
                        spec.check(en.getValue());
                    } catch (ConfigException ce) {
                        resp.put("ok", false).put("code", ce.code()).put("error", ce.render());
                        sendJson(ex, resp);
                        return;
                    }
                }
                if (!ignored.isEmpty()) {
                    ArrayNode ig = resp.putArray("ignoredOptions");
                    for (String k : ignored) {
                        ig.add(k);
                    }
                }
            }
            if (agents != null && AgentModuleRegistry.versionOf(agents) == null) {
                resp.put("ok", false).put("code", "MOD-001").put("error", "agent module not found: " + agents);
                sendJson(ex, resp);
                return;
            }
            if (fire != null && !FireModelRegistry.isKnown(fire)) {
                resp.put("ok", false).put("code", "MOD-001").put("error", "fire model not found: " + fire);
                sendJson(ex, resp);
                return;
            }
            if (smoke != null && !SmokeModelRegistry.isKnown(smoke)) {
                resp.put("ok", false).put("code", "MOD-001").put("error", "smoke model not found: " + smoke);
                sendJson(ex, resp);
                return;
            }
            if (env != null && !EnvironmentRegistry.isKnown(env)) {
                resp.put("ok", false).put("code", "MOD-001").put("error", "environment provider not found: " + env);
                sendJson(ex, resp);
                return;
            }

            // 运行中热改：不重建、不清零，只把新值交给模块；改了什么记进 run 目录的
            // agent-options-hot.jsonl（与启动配置 agent-options.json 分开，便于事后追溯）
            if (hot) {
                if (controller.ctx == null || controller.ctx.agentModule == null) {
                    resp.put("ok", false).put("error", "尚未加载智能体模块，无法热改");
                    sendJson(ex, resp);
                    return;
                }
                if (agents != null && !agents.equals(controller.ctx.agentModule.id())) {
                    resp.put("ok", false).put("error", "热改不支持同时切换智能体模块；换模块请走重建");
                    sendJson(ex, resp);
                    return;
                }
                if (opts.isEmpty()) {
                    resp.put("ok", false).put("error", "没有要热改的参数");
                    sendJson(ex, resp);
                    return;
                }
                String mid = controller.ctx.agentModule.id();
                java.util.Map<String, AgentOptionSpec> idx = AgentModuleRegistry.optionSpecIndex(mid);
                java.util.List<String> notHot = new java.util.ArrayList<String>();
                for (String k : opts.keySet()) {
                    AgentOptionSpec spec = idx.get(k);
                    if (spec == null || !spec.hot()) {
                        notHot.add(k);
                    }
                }
                if (!notHot.isEmpty()) {
                    resp.put("ok", false).put("code", AgentOptionSpec.CODE_BAD_OPTION)
                            .put("error", "以下参数不支持热改（需重建）：" + String.join(", ", notHot));
                    sendJson(ex, resp);
                    return;
                }
                ArrayNode applied = resp.putArray("applied");
                ObjectNode prev = resp.putObject("previous");
                for (java.util.Map.Entry<String, String> en : opts.entrySet()) {
                    AgentOptionSpec spec = idx.get(en.getKey());
                    String old = controller.hotAgentOptions.containsKey(en.getKey())
                            ? controller.hotAgentOptions.get(en.getKey())
                            : controller.ctx.agentModule.optionValue(en.getKey());
                    if (old == null) {
                        old = spec.dflt();
                    }
                    if (controller.ctx.agentModule.applyOption(en.getKey(), en.getValue())) {
                        controller.hotAgentOptions.put(en.getKey(), en.getValue());
                        controller.ctx.recordHotOption(en.getKey(), old, en.getValue(), controller.ctx.step);
                        applied.add(en.getKey());
                        prev.put(en.getKey(), old == null ? "" : old);
                    } else {
                        notHot.add(en.getKey());
                    }
                }
                if (!notHot.isEmpty()) {
                    resp.put("ok", false).put("code", AgentOptionSpec.CODE_BAD_OPTION)
                            .put("error", "模块拒绝热改：" + String.join(", ", notHot));
                    sendJson(ex, resp);
                    return;
                }
                resp.put("ok", true);
                resp.put("hot", true);
                resp.put("step", controller.ctx.step);
                resp.put("note", "参数已热更新（未重建、仿真状态保留）");
                sendJson(ex, resp);
                return;
            }

            String prevAgents = controller.selAgents;
            String prevFire = controller.selFire;
            String prevSmoke = controller.selSmoke;
            String prevEnv = controller.selEnv;
            if (agents != null) { controller.selAgents = agents; }
            if (fire != null) { controller.selFire = fire; }
            if (smoke != null) { controller.selSmoke = smoke; }
            if (env != null) { controller.selEnv = env; }

            // 阶段 2：环境构件是只读视图，单独切换时走轻量事务（不清零仿真、不重启自动步进）。
            boolean envOnly = env != null && agents == null && fire == null && smoke == null;
            if (envOnly) {
                try {
                    EnvironmentSpec spec = controller.reconfigureEnvironment(env);
                    resp.put("ok", true);
                    ObjectNode ec = resp.putObject("current");
                    ec.put("environment", env);
                    ec.put("environmentVersion", nonNull(EnvironmentRegistry.versionOf(env)));
                    resp.put("environmentSource", spec.source);
                    resp.put("passabilityHash", spec.passabilityHash);
                    resp.put("note", "环境构件已切换（只读视图，仿真状态保留）");
                } catch (ConfigException ce) {
                    controller.selEnv = prevEnv;
                    resp.put("ok", false).put("code", ce.code()).put("error", ce.render());
                }
                sendJson(ex, resp);
                return;
            }
            try {
                ScenarioConfig fresh = new ConfigLoader().load(controller.configPath);
                // 选项必须在 applyComponentSelection 之前就位：componentSignature 要把它算进
                // configHash，否则同一切法不同参数会落到同一个 run 目录
                controller.pendingAgentOptions.clear();
                controller.pendingAgentOptions.putAll(opts);
                controller.hotAgentOptions.clear();   // 重建后热改层作废，一切以新启动配置为准
                controller.applyComponentSelection(fresh);
                controller.loadConfig(fresh, outRoot);
                controller.startAuto();
                resp.put("ok", true);
                ObjectNode cur = resp.putObject("current");
                cur.put("agents", controller.ctx.agentModule.id());
                cur.put("agentsVersion", controller.ctx.agentModule.version());
                cur.put("fire", controller.ctx.fire.id());
                cur.put("fireVersion", controller.ctx.fire.version());
                cur.put("smoke", controller.ctx.smoke.id());
                cur.put("smokeVersion", controller.ctx.smoke.version());
                cur.put("environment", controller.activeEnvId());
                cur.put("environmentVersion", nonNull(EnvironmentRegistry.versionOf(controller.activeEnvId())));
                ObjectNode optOut = cur.putObject("agentOptions");
                for (java.util.Map.Entry<String, String> en : controller.pendingAgentOptions.entrySet()) {
                    optOut.put(en.getKey(), en.getValue());
                }
                resp.put("note", "已按新构件重建仿真（状态清零）");
            } catch (ConfigException ce) {
                controller.selAgents = prevAgents;
                controller.selFire = prevFire;
                controller.selSmoke = prevSmoke;
                controller.selEnv = prevEnv;
                resp.put("ok", false).put("code", ce.code()).put("error", ce.render());
            } catch (Exception e) {
                controller.selAgents = prevAgents;
                controller.selFire = prevFire;
                controller.selSmoke = prevSmoke;
                controller.selEnv = prevEnv;
                resp.put("ok", false).put("error", String.valueOf(e.getMessage()));
            }
            sendJson(ex, resp);
        }

        private String textOf(com.fasterxml.jackson.databind.JsonNode node, String field) {
            if (node == null) {
                return null;
            }
            com.fasterxml.jackson.databind.JsonNode v = node.get(field);
            if (v == null || v.isNull()) {
                return null;
            }
            String s = v.asText();
            return s.isEmpty() ? null : s;
        }
    }

    private static String nonNull(String s) {
        return s == null ? "" : s;
    }

    /** 取查询串里的单个参数（已 URL 解码）；不存在返回 null。 */
    private static String queryParam(String query, String key) {
        if (query == null || query.isEmpty()) {
            return null;
        }
        for (String kv : query.split("&")) {
            int eq = kv.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            if (key.equals(kv.substring(0, eq))) {
                try {
                    return URLDecoder.decode(kv.substring(eq + 1), StandardCharsets.UTF_8.name());
                } catch (Exception e) {
                    return kv.substring(eq + 1);
                }
            }
        }
        return null;
    }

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

    /**
     * 阶段 B / B4：3D 几何增强层端点。
     *
     * <p>只把 {@link BuildingGeometry#solids()} 暴露给建模视图；{@code /state} 与
     * {@code com.masonfire.output.FrameRenderer} 仍消费单层 2D 网格。几何缺失时返回 {@code available:false}
     * 与 {@code fallback:"2D"}，服务不报错、仿真照常（FR-05 降级路径）。
     */
    final class BimGeometryHandler implements HttpHandler {
        private static final int MAX_SOLIDS = 2000;

        @Override
        public void handle(HttpExchange ex) throws IOException {
            ObjectNode root = mapper.createObjectNode();
            ArrayNode solids = mapper.createArrayNode();
            ArrayNode storeys = mapper.createArrayNode();
            ArrayNode warnings = mapper.createArrayNode();
            BuildingGeometry g = controller.ctx == null ? null : (BuildingGeometry) controller.ctx.geometry;
            boolean available = g != null && g.has3D();

            root.put("available", available);
            root.put("spatialModel", "grid2d");
            root.put("note", "3D geometry is visualisation-only; never written back to simulation state");

            if (available) {
                String storey = controller.cfg != null && controller.cfg.bimPlan != null
                        ? controller.cfg.bimPlan.storeyName : null;
                root.put("storey", storey);
                root.put("unitMetersPerUnit", g.unit().metersPerUnit());
                root.put("schema", g.schema());
                root.put("inputHash", g.inputHash());
                for (Storey s : g.storeys()) {
                    ObjectNode o = mapper.createObjectNode();
                    o.put("name", s.name);
                    o.put("index", s.index);
                    o.put("elevationM", s.elevationM);
                    storeys.add(o);
                }
                int emitted = 0;
                for (Solid3D s : g.solids()) {
                    if (emitted++ >= MAX_SOLIDS) {
                        warnings.add("3D solids truncated at " + MAX_SOLIDS);
                        break;
                    }
                    ObjectNode o = mapper.createObjectNode();
                    o.put("kind", s.kind);
                    o.put("storey", s.storey);
                    o.put("baseZ", s.baseZ);
                    o.put("heightM", s.heightM);
                    ArrayNode poly = mapper.createArrayNode();
                    for (double v : s.polygonXY) {
                        poly.add(v);
                    }
                    o.set("polygonXY", poly);
                    solids.add(o);
                }
                root.put("solidCount", Math.min(g.solids().size(), MAX_SOLIDS));
                for (String w : g.warnings()) {
                    warnings.add(w);
                }
                root.putNull("fallback");
            } else {
                root.put("solidCount", 0);
                root.put("fallback", "2D");
                warnings.add("3D geometry unavailable; falling back to 2D frame renderer");
            }
            root.set("storeys", storeys);
            root.set("solids", solids);
            root.set("warnings", warnings);
            sendJson(ex, root);
        }
    }

    /**
     * GET /environment —— environment-v1 唯一环境契约。
     *
     * <p>前端只从这里拿 {@code grid.cellSizeM} / {@code world.originOffset} /
     * {@code render.modelUrl}，不再直接 fetch semantic_info.json、不再从 /state 猜尺度。
     */
    final class EnvironmentHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange ex) throws IOException {
            sendJson(ex, EnvironmentContract.toJson(mapper, controller.environmentSpec()));
        }
    }
}

