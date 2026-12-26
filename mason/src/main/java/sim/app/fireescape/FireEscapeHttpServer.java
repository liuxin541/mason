package sim.app.fireescape;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.masonfire.config.ConfigException;
import com.masonfire.config.ScenarioConfig;
import com.masonfire.env.EnvironmentContract;
import com.masonfire.env.EnvironmentInput;
import com.masonfire.env.EnvironmentRegistry;
import com.masonfire.env.EnvironmentSpec;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpExchange;
import sim.engine.RandomSequence;
import sim.engine.Schedule;
import sim.engine.Steppable;

import javax.imageio.ImageIO;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.*;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.List;
import java.util.concurrent.*;
import java.util.Base64;
import java.util.zip.GZIPOutputStream;

public class FireEscapeHttpServer {
    private static FireEscape model;
    private static HttpServer server;
    private static String htmlContent;
    private static final ObjectMapper JSON = new ObjectMapper();
    /** 阶段 1：环境契约缓存；/environment 与 /state 的坐标字段都从这里派生。 */
    private static EnvironmentSpec environment;
    /** 阶段 2：旧引擎也支持环境构件切换（只读视图，不改 MASON SimState）。 */
    private static String envProvider;
    private static String envCachedProvider;
    private static ScheduledExecutorService stepScheduler;
    private static volatile boolean autoStepRunning = false;
    private static int stepIntervalMs = 500;  // 1x速度=1倍实时(每步0.5s, 每秒2步)
    private static volatile int speedMultiplier = 1;

    private static FireSpread fireSpread;
    private static int[][] customObstacles = null;
    private static int[][] customInside = null;
    private static List<int[]> customFireSources = null;
    private static boolean noFireMode = false;  // ★ 无火模式：只观察人员行为，不点火
    /** V1.3 通用化：老引擎侧的只读实时分析师（与通用页面 fireescape.html 的 AI 页签对齐；无 key 自动 disabled）。 */
    private static com.masonfire.llm.advice.AnalystService analyst;
    private static LegacyDigestSource digestSource;

    // ---- 一键启动配置参数 ----
    private static int serverPort = 8080;
    private static boolean autoOpenBrowser = true;

    public FireEscapeHttpServer(FireEscape sim) { model = sim; }

    public void start() throws IOException {
        loadHtmlContent();
        initModel();
        initLlm();
        server = HttpServer.create(new InetSocketAddress(serverPort), 0);
        server.createContext("/", cors(new IndexHandler()));
        server.createContext("/ifc_output", cors(new StaticFileHandler("ifc_output")));
        // Blender 外观模型（与主入口同一处理器，classpath 提供 /models/*.glb）
        server.createContext("/models", cors(new com.masonfire.server.ModelsHandler("/models")));
        // 阶段 1：唯一环境契约（前端不再直接 fetch semantic_info.json）
        server.createContext("/environment", cors(new EnvironmentHandler()));
        // 阶段 2：旧引擎提供最小构件清单/重建端点，只支持环境构件（fire/smoke/agents 是一体化 SimState）。
        server.createContext("/components", cors(new EnvComponentsHandler()));
        server.createContext("/reconfigure", cors(new EnvReconfigureHandler()));
        server.createContext("/state", cors(new StateHandler()));
        server.createContext("/smokeVolume", cors(new SmokeVolumeHandler()));
        server.createContext("/command", cors(new CommandHandler()));
        server.createContext("/listMaps", cors(new ListMapsHandler()));
        server.createContext("/loadMap", cors(new LoadMapHandler()));
        server.createContext("/saveMap", cors(new SaveMapHandler()));
        server.createContext("/uploadMapImage", cors(new UploadMapImageHandler()));
        server.createContext("/setBoundary", cors(new SetBoundaryHandler()));
        server.createContext("/setFireSources", cors(new SetFireSourcesHandler()));
        // V1.3 通用化：与 SimHttpServer 同名同结构的 /llm/* 端点——本引擎（老引擎 MASON）只支持
        // 只读实时分析师（真实摘要，来源 moduleId=legacy-mason）；指挥与场景生成显式返回不支持 + 切引擎引导。
        server.createContext("/llm/advice/latest", cors(new LegacyLlmAdviceHandler()));
        server.createContext("/llm/analyze", cors(new LegacyLlmAnalyzeHandler()));
        server.createContext("/llm/advice/apply", cors(new LegacyLlmApplyHandler()));
        server.createContext("/llm/commander", cors(new LegacyLlmCommanderHandler()));
        server.createContext("/llm/generate", cors(new LegacyLlmGenerateHandler()));
        server.createContext("/llm/buildingReview", cors(new LegacyLlmBuildingReviewHandler()));
        // V3-15：老引擎没有新引擎的运行摘要/output 指标事实源，显式不支持 + 切引擎引导
        server.createContext("/llm/debrief", cors(new LegacyLlmDebriefHandler()));
        server.setExecutor(Executors.newCachedThreadPool());
        server.start();
        System.out.println("Web 界面已启动: http://localhost:" + serverPort);
    }

    /** V1.3：初始化老引擎侧实时分析师（只读旁路；初始化失败不影响仿真与页面）。 */
    private static void initLlm() {
        try {
            digestSource = new LegacyDigestSource(model);
            com.masonfire.llm.LlmClient llm = com.masonfire.llm.LlmClients.fromEnv(null);
            if (analyst != null) {
                try { analyst.close(); } catch (RuntimeException ignored) { /* 关闭异常不阻断 */ }
            }
            analyst = new com.masonfire.llm.advice.AnalystService(digestSource, llm, null);
            System.out.println("[LLM] 老引擎实时分析师已初始化：" + llm.describe());
        } catch (Throwable t) {
            System.out.println("[LLM] 老引擎实时分析师初始化失败（不影响仿真）：" + t);
        }
    }

    /** 每次步进后调用（异常隔离）：分析旁路按墙钟节流，不阻塞步进线程。 */
    private static void tickAnalyst() {
        com.masonfire.llm.advice.AnalystService a = analyst;
        if (a == null) return;
        try { a.tick(); } catch (RuntimeException ignored) { /* 分析旁路失败不影响仿真 */ }
    }

    /** 测试用：实际监听端口（port=0 时由系统分配）。 */
    static int boundPort() {
        return server == null ? -1 : server.getAddress().getPort();
    }

    /** 测试用：停自动步进、停 HTTP、关分析线程。 */
    static void stopForTest() {
        stopAutoStep();
        if (server != null) {
            server.stop(0);
            server = null;
        }
        com.masonfire.llm.advice.AnalystService a = analyst;
        analyst = null;
        if (a != null) {
            try { a.close(); } catch (RuntimeException ignored) { /* ignore */ }
        }
    }

    /** 跨域包装：允许前端从另一端口（新引擎 8089）访问本服务，实现引擎热切换。 */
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

    // ---- 原版速度控制 ----
    // 基础间隔500ms: 每步0.5s物理时间, 1x速度=1倍实时(每秒2步=1s物理时间)
    private static void setSpeed(int multiplier) {
        if (multiplier < 1) multiplier = 1;
        speedMultiplier = multiplier;
        int newInterval = 500 / multiplier;
        if (newInterval < 10) newInterval = 10;
        boolean wasRunning = autoStepRunning;
        if (wasRunning) stopAutoStep();
        stepIntervalMs = newInterval;
        if (wasRunning) startAutoStep();
        System.out.println("速度设置为 " + multiplier + " 倍，步进间隔 " + stepIntervalMs + "ms");
    }

    private static void startAutoStep() {
        if (autoStepRunning) return;
        if (stepScheduler == null || stepScheduler.isShutdown()) {
            if (stepScheduler != null && !stepScheduler.isTerminated()) {
                stepScheduler.shutdownNow();
                try { if (!stepScheduler.awaitTermination(1, TimeUnit.SECONDS)) {} } catch (InterruptedException ignored) {}
            }
            stepScheduler = Executors.newSingleThreadScheduledExecutor();
        }
        autoStepRunning = true;
        stepScheduler.scheduleAtFixedRate(() -> {
            try {
                if (autoStepRunning) { model.schedule.step(model); tickAnalyst(); }
            } catch (Throwable t) { System.out.println("[STEP-EX] " + t + " @ " + java.util.Arrays.toString(t.getStackTrace())); }
        }, 0, stepIntervalMs, TimeUnit.MILLISECONDS);
    }

    private static void stopAutoStep() {
        autoStepRunning = false;
        if (stepScheduler != null && !stepScheduler.isShutdown()) {
            stepScheduler.shutdownNow();
            stepScheduler = null;
        }
    }

    private static int[][] generateInsideFromObstacles(int[][] obstacles) {
        int w = obstacles.length, h = obstacles[0].length;
        int[][] inside = new int[w][h];
        for (int i = 0; i < w; i++) Arrays.fill(inside[i], 0);
        int cx = w/2, cy = h/2;
        int[][] dirs = {{0,0},{1,0},{-1,0},{0,1},{0,-1}};
        int seedX=-1, seedY=-1;
        for (int[] d : dirs) { int nx = cx+d[0], ny = cy+d[1]; if (nx>=0 && nx<w && ny>=0 && ny<h && obstacles[nx][ny]!=1) { seedX=nx; seedY=ny; break; } }
        if (seedX==-1) return inside;
        Queue<int[]> q = new LinkedList<>();
        q.add(new int[]{seedX, seedY}); inside[seedX][seedY]=1;
        while (!q.isEmpty()) {
            int[] p = q.poll();
            for (int dx=-1; dx<=1; dx++) for (int dy=-1; dy<=1; dy++) {
                if (dx==0 && dy==0) continue;
                int nx = p[0]+dx, ny = p[1]+dy;
                if (nx>=0 && nx<w && ny>=0 && ny<h && inside[nx][ny]==0 && obstacles[nx][ny]!=1) {
                    inside[nx][ny]=1; q.add(new int[]{nx,ny});
                }
            }
        }
        return inside;
    }

    private static void syncInsideGridWithObstacles() {
        for (int i=0; i<model.gridWidth; i++)
            for (int j=0; j<model.gridHeight; j++)
                for (int z=0; z<model.gridDepth; z++) {
                    int type = model.obstacleGrid.get(i,j,z);
                    // 墙、柱、窗都是实体障碍；窗只参与围护，不能像门一样恢复为室内通道。
                    if (type == FireEscape.TYPE_WALL ||
                            type == FireEscape.TYPE_COLUMN ||
                            type == FireEscape.TYPE_WINDOW)
                        model.insideGrid.set(i,j,z,0);
                }
    }

    private static void initModel() {
        model.start();
        if (customObstacles != null) {
            for (int z=0; z<model.gridDepth; z++) {
                for (int i=0; i<model.gridWidth && i<customObstacles.length; i++)
                    for (int j=0; j<model.gridHeight && j<customObstacles[i].length; j++) {
                        model.obstacleGrid.set(i,j,z,customObstacles[i][j]);
                        if (customObstacles[i][j]==2) model.fuelGrid.set(i,j,z,model.fuelCapacity);
                        else model.fuelGrid.set(i,j,z,0);
                    }
            }
        }
        if (customInside != null) {
            for (int i=0; i<model.gridWidth; i++) for (int j=0; j<model.gridHeight; j++) {
                for (int z=0; z<model.gridDepth; z++) model.insideGrid.set(i, j, z, customInside[i][j]);
            }
        } else {
            if (customObstacles != null) {
                int[][] auto = generateInsideFromObstacles(customObstacles);
                for (int i=0; i<model.gridWidth; i++) for (int j=0; j<model.gridHeight; j++) {
                    for (int z=0; z<model.gridDepth; z++) model.insideGrid.set(i,j,z,auto[i][j]);
                }
                customInside = auto;
            }
        }
        // ★ 仅2D自定义地图模式需要同步（voxel模型和简单房间已有正确的3D insideGrid）
        if (customObstacles != null) syncInsideGridWithObstacles();

        if (noFireMode) {
            // ★ 无火模式：清空火源，火场保持环境温度
            model.fireSourcePositions.clear();
            for (int i=0; i<model.gridWidth; i++)
                for (int j=0; j<model.gridHeight; j++)
                    for (int z=0; z<model.gridDepth; z++)
                        model.fireGrid.set(i, j, z, FireEscape.T_AMBIENT);
        } else if (customFireSources != null && !customFireSources.isEmpty()) {
            model.fireSourcePositions.clear();
            for (int[] p : customFireSources) {
                // 方案C修复: 火源z不再写死0(可能在地下/楼板下), 改为找该列最低室内格
                int zf = model.findLowestInteriorZ(p[0], p[1]);
                if (zf >= 0)
                    model.fireSourcePositions.add(new int[]{p[0], p[1], zf});
            }
            if (model.fireSourcePositions.isEmpty()) model.generateRandomFireSources();
            model.initMultipleFireSources();
        } else {
            model.fireSourcePositions.clear();
            model.generateRandomFireSources();
            model.initMultipleFireSources();
        }
        model.initExits();
        // 方案A微调2: 楼板开竖井(模拟楼梯井/竖井, 烟可向上层蔓延, 多层冒烟更真实)
        // 找楼板层(墙占比>55%的水平层), 在若干位置打通竖井列
        List<Integer> slabZs = new ArrayList<Integer>();
        for (int z = 1; z < model.gridDepth - 1; z++) {
            int wallCount = 0, total = 0;
            for (int x = 0; x < model.gridWidth; x++) for (int y = 0; y < model.gridHeight; y++) {
                if (model.obstacleGrid.get(x, y, z) == FireEscape.TYPE_WALL) wallCount++;
                total++;
            }
            if (wallCount * 100 / total > 55) slabZs.add(z);
        }
                // 方案B微调: 竖井选点重写 — 只选"上下层都是楼内(inside=1)、中间是楼板墙"的列, 确保竖井真在楼内贯通
        List<int[]> candidates = new ArrayList<int[]>();
        for (int sx = 4; sx < model.gridWidth - 4; sx++) {
            for (int sy = 4; sy < model.gridHeight - 4; sy++) {
                for (int z : slabZs) {
                    if (z - 1 < 0 || z + 1 >= model.gridDepth) continue;
                    if (model.obstacleGrid.get(sx, sy, z) != FireEscape.TYPE_WALL) continue;
                    if (model.insideGrid.get(sx, sy, z-1) != 1) continue;
                    if (model.insideGrid.get(sx, sy, z+1) != 1) continue;
                    candidates.add(new int[]{sx, sy, z});
                    break;
                }
            }
        }
        // ★ 修复: 楼梯间整截面打通楼板 — 找到所有TYPE_STAIR的(x,y)投影, 在所有楼板层打通
        // 真实火灾中楼梯间是完整垂直井道, 烟可在整个楼梯间截面上升(原实现只开3个1x1小洞, 烟根本上不去)
        List<int[]> stairXYList = new ArrayList<int[]>();
        boolean[][] stairXYFlag = new boolean[model.gridWidth][model.gridHeight];
        for (int x = 0; x < model.gridWidth; x++) {
            for (int y = 0; y < model.gridHeight; y++) {
                for (int z = 0; z < model.gridDepth; z++) {
                    if (model.obstacleGrid.get(x, y, z) == FireEscape.TYPE_STAIR) {
                        if (!stairXYFlag[x][y]) { stairXYFlag[x][y] = true; stairXYList.add(new int[]{x, y}); }
                        break;
                    }
                }
            }
        }
        int stairShaftCells = 0;
        for (int[] sp : stairXYList) {
            int sx = sp[0], sy = sp[1];
            for (int z : slabZs) {
                if (model.obstacleGrid.get(sx, sy, z) == FireEscape.TYPE_WALL) {
                    model.obstacleGrid.set(sx, sy, z, 0);
                    model.insideGrid.set(sx, sy, z, 1);
                    stairShaftCells++;
                }
            }
        }
        System.out.println("[BIM] 楼梯间竖井打通: " + stairXYList.size() + " 个楼梯间位置, 打通 " + stairShaftCells + " 个楼板格");

        int shaftMade = 0;
        int nCand = candidates.size();
        if (nCand > 0) {
            // ★ 修复: 竖井贯穿整栋楼(原实现只在z±2开5格, 其他楼层楼板仍挡住)
            List<int[]> shaftPicks = new ArrayList<int[]>();
            for (int seg = 0; seg < 3 && shaftMade < 3; seg++) {
                int lo = seg * nCand / 3, hi = (seg+1) * nCand / 3;
                if (hi <= lo) hi = lo + 1;
                shaftPicks.add(candidates.get((lo + hi) / 2));
                shaftMade++;
            }
            for (int[] pick : shaftPicks) {
                int sx = pick[0], sy = pick[1];
                for (int z : slabZs) {
                    if (model.obstacleGrid.get(sx, sy, z) == FireEscape.TYPE_WALL) {
                        model.obstacleGrid.set(sx, sy, z, 0);
                        model.insideGrid.set(sx, sy, z, 1);
                    }
                }
            }
        }
        System.out.println("[BIM] 竖井开洞: " + shaftMade + " 个 (楼板层=" + slabZs.size() + " 火源=(" + (model.fireSourcePositions.isEmpty() ? "无" : (model.fireSourcePositions.get(0)[0] + "," + model.fireSourcePositions.get(0)[1])) + "))");
        // 方案A修复: custom网格覆盖与火源重选都在 model.start() 之后, 需在此按最终网格重建 insideCells,
        // 否则火源柱/新内部格不在回写-clamp-冷却覆盖范围, 烟浓度无限累积且不衰减
        model.insideCells.clear();
        for (int x = 0; x < model.gridWidth; x++)
            for (int y = 0; y < model.gridHeight; y++)
                for (int z = 0; z < model.gridDepth; z++)
                    if (model.insideGrid.get(x, y, z) == 1 && model.obstacleGrid.get(x, y, z) != FireEscape.TYPE_WALL)
                        model.insideCells.add(new int[]{x, y, z});
        System.out.println("[BIM] insideCells 重建(initModel后): " + model.insideCells.size() + " 个内部格, 火源=" + (model.fireSourcePositions.isEmpty() ? "无" : ("(" + model.fireSourcePositions.get(0)[0] + "," + model.fireSourcePositions.get(0)[1] + "," + model.fireSourcePositions.get(0)[2] + ")")));
        model.deadByFire = 0;
        model.deadBySmoke = 0;
        model.schedule.clear();
        Steppable[] agents = Person.spawnPopulation(model);
        if (agents.length > 0) model.schedule.scheduleRepeating(new RandomSequence(agents));
        fireSpread = new FireSpread();
        model.schedule.scheduleRepeating(Schedule.EPOCH, 1, fireSpread, 1);
    }

    private static void resetModel() {
        boolean wasRunning = autoStepRunning;
        if (wasRunning) stopAutoStep();
        initModel();
        if (wasRunning) startAutoStep();
    }

    private static void fillInsideFromPolygon(List<int[]> points) {
        if (points.size() < 3) return;
        int[][] mask = new int[model.gridWidth][model.gridHeight];
        for (int i=0; i<model.gridWidth; i++) Arrays.fill(mask[i],0);
        Polygon polygon = new Polygon();
        for (int[] p : points) polygon.addPoint(p[0], p[1]);
        for (int x=0; x<model.gridWidth; x++) for (int y=0; y<model.gridHeight; y++)
            if (polygon.contains(x,y)) mask[x][y]=1;
        customInside = mask;
        resetModel();
    }

    private static void loadMapFile(String mapName) throws IOException {
        File mapFile = new File(mapName);
        if (!mapFile.exists()) throw new FileNotFoundException("地图不存在: "+mapName);
        List<int[]> rows = new ArrayList<>(), insideRows = new ArrayList<>(), fireRows = new ArrayList<>();
        boolean readingInside=false, readingFire=false;
        try (BufferedReader br = new BufferedReader(new FileReader(mapFile))) {
            String line;
            while ((line = br.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty()) continue;
                if (line.startsWith("#inside")) { readingInside=true; readingFire=false; continue; }
                if (line.startsWith("#firesources")) { readingFire=true; readingInside=false; continue; }
                String[] parts = line.split(",");
                int[] row = new int[parts.length];
                for (int i=0; i<parts.length; i++) row[i] = Integer.parseInt(parts[i].trim());
                if (readingInside) insideRows.add(row);
                else if (readingFire) fireRows.add(row);
                else rows.add(row);
            }
        }
        if (rows.isEmpty()) throw new IOException("地图文件缺少障碍物数据");
        int width = rows.get(0).length, height = rows.size();
        if (width != model.gridWidth || height != model.gridHeight)
            throw new IllegalArgumentException("地图尺寸不匹配");
        customObstacles = new int[width][height];
        for (int x=0; x<width; x++) for (int y=0; y<height; y++) customObstacles[x][y] = rows.get(y)[x];
        if (!insideRows.isEmpty()) {
            customInside = new int[width][height];
            for (int x=0; x<width; x++) for (int y=0; y<height; y++) customInside[x][y] = insideRows.get(y)[x];
        } else { customInside = null; }
        customFireSources = new ArrayList<>();
        if (!fireRows.isEmpty()) { for (int[] row : fireRows) { if (row.length >= 2) customFireSources.add(new int[]{row[0], row[1]}); } } else { customFireSources = null; }
        resetModel();
    }

    private static void saveMapFile(String mapName, int[][] obstacles) throws IOException {
        try (BufferedWriter bw = new BufferedWriter(new FileWriter(mapName))) {
            for (int y=0; y<model.gridHeight; y++) {
                StringBuilder sb = new StringBuilder();
                for (int x=0; x<model.gridWidth; x++) { if (x>0) sb.append(","); sb.append(obstacles[x][y]); }
                bw.write(sb.toString()); bw.newLine();
            }
            bw.write("#inside"); bw.newLine();
            int[][] inside = customInside != null ? customInside : new int[model.gridWidth][model.gridHeight];
            for (int y=0; y<model.gridHeight; y++) {
                StringBuilder sb = new StringBuilder();
                for (int x=0; x<model.gridWidth; x++) { if (x>0) sb.append(","); sb.append(inside[x][y]); }
                bw.write(sb.toString()); bw.newLine();
            }
            bw.write("#firesources"); bw.newLine();
            for (int[] p : model.fireSourcePositions) { bw.write(p[0]+","+p[1]); bw.newLine(); }
        }
    }

    /**
     * 静态文件处理器：将 URL 路径映射到本地文件目录，防止路径穿越攻击。
     */
    static class StaticFileHandler implements HttpHandler {
        private final File baseDir;

        public StaticFileHandler(String dir) {
            this.baseDir = new File(dir);
        }

        @Override
        public void handle(HttpExchange exchange) throws IOException {
            String path = exchange.getRequestURI().getPath();
            // 去掉上下文前缀 "/ifc_output"
            if (path.startsWith("/ifc_output")) path = path.substring("/ifc_output".length());
            if (path.startsWith("/")) path = path.substring(1);
            if (path.isEmpty()) path = "index.html";

            // 安全：防止路径穿越
            File requested = new File(baseDir, path);
            File canonical = requested.getCanonicalFile();
            if (!canonical.getPath().startsWith(baseDir.getCanonicalPath())) {
                exchange.sendResponseHeaders(403, -1);
                return;
            }
            if (!canonical.exists() || canonical.isDirectory()) {
                exchange.sendResponseHeaders(404, -1);
                return;
            }

            String contentType = guessContentType(canonical.getName());
            byte[] data = Files.readAllBytes(canonical.toPath());
            exchange.getResponseHeaders().set("Content-Type", contentType + ";charset=UTF-8");
            exchange.getResponseHeaders().set("Content-Length", String.valueOf(data.length));
            exchange.sendResponseHeaders(200, data.length);
            try (OutputStream os = exchange.getResponseBody()) { os.write(data); }
        }

        private static String guessContentType(String name) {
            String lower = name.toLowerCase();
            if (lower.endsWith(".glb") || lower.endsWith(".gltf")) return "model/gltf-binary";
            if (lower.endsWith(".json")) return "application/json";
            if (lower.endsWith(".voxel")) return "application/octet-stream";
            if (lower.endsWith(".png")) return "image/png";
            if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "image/jpeg";
            if (lower.endsWith(".gif")) return "image/gif";
            if (lower.endsWith(".html")) return "text/html";
            if (lower.endsWith(".js")) return "application/javascript";
            if (lower.endsWith(".css")) return "text/css";
            return "application/octet-stream";
        }
    }

    static class IndexHandler implements HttpHandler {
        @Override public void handle(HttpExchange exchange) throws IOException {
            byte[] bytes = htmlContent.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/html;charset=UTF-8");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) { os.write(bytes); }
        }
    }

    // ================================================================
    // V1.3 通用化：老引擎侧 /llm/* 端点（与 SimHttpServer 同名同结构）
    //   /llm/advice/latest + /llm/analyze：只读实时分析师（真实摘要，来源 legacy-mason）
    //   /llm/advice/apply：老引擎没有 guidance/hold/blockExit 原语 → 显式拒绝并引导切新引擎
    //   /llm/commander：老引擎没有在线指挥 → 固定 off + hint
    //   /llm/generate：老引擎只加载 .map/体素、不加载场景配置 JSON → 显式不支持 + hint
    // ================================================================

    static final String LEGACY_NO_APPLY = "当前引擎为老引擎 MASON：不支持干预采纳（无 guidance/hold/blockExit 原语）；"
            + "AI 建议仅作参考，指挥与采纳请切换到新引擎 SimEngine（8089）";
    static final String LEGACY_NO_COMMAND = "当前引擎为老引擎 MASON：不支持在线指挥（无干预原语）；"
            + "请点顶部「⚙️ 引擎」切换到新引擎 SimEngine（8089）使用规则基线与 LLM 指挥";
    static final String LEGACY_NO_GENERATE = "当前引擎为老引擎 MASON：不支持场景生成（只加载 .map / 体素，不加载场景配置 JSON）；"
            + "请点顶部「⚙️ 引擎」切换到新引擎 SimEngine（8089）使用 AI 场景生成";
    static final String LEGACY_NO_REVIEW = "当前引擎为老引擎 MASON：不支持全楼同场 AI 诊断（没有 /buildingSummary 与折展全楼场景）；"
            + "请点顶部「⚙️ 引擎」切换到新引擎 SimEngine（8089）使用全楼诊断";
    static final String LEGACY_NO_DEBRIEF = "当前引擎为老引擎 MASON：不支持仿真复盘报告（没有新引擎的运行摘要与 output 指标事实源）；"
            + "请点顶部「⚙️ 引擎」切换到新引擎 SimEngine（8089）使用复盘报告";

    /** GET /llm/advice/latest：AnalystService.View JSON + 当前摘要卡（与新引擎同字段）。 */
    static class LegacyLlmAdviceHandler implements HttpHandler {
        @Override public void handle(HttpExchange ex) throws IOException {
            ObjectNode resp = JSON.createObjectNode();
            com.masonfire.llm.advice.AnalystService a = analyst;
            if (a == null) {
                resp.put("enabled", false).put("status", "no_run");
            } else {
                resp.setAll(a.latestJson());
            }
            LegacyDigestSource src = digestSource;
            com.masonfire.llm.digest.StateDigest d = src == null ? null : src.latest();
            if (d != null) {
                resp.set("digest", d.toJson());
            }
            resp.put("engine", LegacyDigestSource.MODULE_ID);
            sendJsonBytes(ex, resp);
        }
    }

    /** POST /llm/analyze：立即分析（忽略节流）；结果轮询 /llm/advice/latest。 */
    static class LegacyLlmAnalyzeHandler implements HttpHandler {
        @Override public void handle(HttpExchange ex) throws IOException {
            ObjectNode resp = JSON.createObjectNode();
            com.masonfire.llm.advice.AnalystService a = analyst;
            if (a == null || !a.available()) {
                resp.put("ok", false).put("enabled", false).put("status", "disabled")
                        .put("error", "LLM 未配置：在项目根目录 config/llm.properties 写 apiKey（或设置环境变量 " + com.masonfire.llm.LlmConfig.ENV_API_KEY + "）后重启服务");
                sendJsonBytes(ex, resp);
                return;
            }
            boolean submitted = a.request(true);
            resp.put("ok", submitted).put("enabled", true).put("status", a.latest().status);
            sendJsonBytes(ex, resp);
        }
    }

    /** POST /llm/advice/apply：老引擎不支持干预采纳。 */
    static class LegacyLlmApplyHandler implements HttpHandler {
        @Override public void handle(HttpExchange ex) throws IOException {
            ObjectNode resp = JSON.createObjectNode();
            resp.put("ok", false).put("error", LEGACY_NO_APPLY).put("engine", LegacyDigestSource.MODULE_ID);
            sendJsonBytes(ex, resp);
        }
    }

    /** GET/POST /llm/commander：老引擎固定 off，切模式返回 ok=false + 原因。 */
    static class LegacyLlmCommanderHandler implements HttpHandler {
        @Override public void handle(HttpExchange ex) throws IOException {
            ObjectNode resp = JSON.createObjectNode();
            if ("POST".equalsIgnoreCase(ex.getRequestMethod())) {
                resp.put("ok", false).put("error", LEGACY_NO_COMMAND);
            }
            resp.put("mode", "off").put("llmAvailable", false)
                    .put("everySteps", 10).put("maxActions", 2)
                    .put("callsUsed", 0).put("maxCalls", 0)
                    .put("decisions", 0).put("actionsApplied", 0).put("actionsFailed", 0).put("inFlight", false)
                    .put("modes", "off").put("hint", LEGACY_NO_COMMAND)
                    .put("engine", LegacyDigestSource.MODULE_ID);
            sendJsonBytes(ex, resp);
        }
    }

    /** GET/POST /llm/generate：老引擎不支持场景生成（列表空 + 明确 hint）。 */
    static class LegacyLlmGenerateHandler implements HttpHandler {
        @Override public void handle(HttpExchange ex) throws IOException {
            ObjectNode resp = JSON.createObjectNode();
            boolean post = "POST".equalsIgnoreCase(ex.getRequestMethod());
            if (post) {
                resp.put("ok", false).put("error", LEGACY_NO_GENERATE);
            } else {
                resp.put("ok", true);
            }
            resp.put("enabled", false).put("engineUnsupported", true).put("hint", LEGACY_NO_GENERATE)
                    .put("engine", LegacyDigestSource.MODULE_ID);
            resp.putArray("generated");
            sendJsonBytes(ex, resp);
        }
    }

    /** GET/POST /llm/buildingReview：老引擎没有全楼同场汇总，显式不支持 + 切引擎引导。 */
    static class LegacyLlmBuildingReviewHandler implements HttpHandler {
        @Override public void handle(HttpExchange ex) throws IOException {
            ObjectNode resp = JSON.createObjectNode();
            boolean post = "POST".equalsIgnoreCase(ex.getRequestMethod());
            if (post) {
                resp.put("ok", false).put("error", LEGACY_NO_REVIEW);
            } else {
                resp.put("ok", true);
            }
            resp.put("enabled", false).put("engineUnsupported", true).put("base", "teaching-building")
                    .put("hint", LEGACY_NO_REVIEW).put("engine", LegacyDigestSource.MODULE_ID)
                    .putNull("last");
            sendJsonBytes(ex, resp);
        }
    }

    /** GET/POST /llm/debrief：老引擎没有新引擎的复盘事实源，显式不支持 + 切引擎引导。 */
    static class LegacyLlmDebriefHandler implements HttpHandler {
        @Override public void handle(HttpExchange ex) throws IOException {
            ObjectNode resp = JSON.createObjectNode();
            boolean post = "POST".equalsIgnoreCase(ex.getRequestMethod());
            if (post) {
                try { while (ex.getRequestBody().read() >= 0) { /* drain */ } } catch (Exception ignore) { /* ignore */ }
                resp.put("ok", false).put("error", LEGACY_NO_DEBRIEF);
            } else {
                resp.put("ok", true);
            }
            resp.put("enabled", false).put("engineUnsupported", true).put("scenarioId", "")
                    .put("hint", LEGACY_NO_DEBRIEF).put("engine", LegacyDigestSource.MODULE_ID);
            resp.putObject("runStatus").put("loaded", false);
            resp.putNull("last");
            sendJsonBytes(ex, resp);
        }
    }

    static class StateHandler implements HttpHandler {
        @Override public void handle(HttpExchange exchange) throws IOException {
            for (int i=0; i<model.gridWidth; i++) for (int j=0; j<model.gridHeight; j++) for (int z=0; z<model.gridDepth; z++)
                if (model.obstacleGrid.get(i,j,z)==1 || model.insideGrid.get(i,j,z)==0) {
                    model.fireGrid.field[i][j][z] = FireEscape.T_AMBIENT;
                    model.smokeGrid.field[i][j][z] = 0.0;
                }
            String json = buildStateJson();
            byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            String ae = exchange.getRequestHeaders().getFirst("Accept-Encoding");
            if (ae != null && ae.toLowerCase().contains("gzip")) {
                ByteArrayOutputStream bos = new ByteArrayOutputStream(bytes.length / 2);
                try (GZIPOutputStream gz = new GZIPOutputStream(bos)) { gz.write(bytes); }
                byte[] gzBytes = bos.toByteArray();
                if (gzBytes.length < bytes.length) {
                    exchange.getResponseHeaders().set("Content-Encoding", "gzip");
                    exchange.sendResponseHeaders(200, gzBytes.length);
                    try (OutputStream os = exchange.getResponseBody()) { os.write(gzBytes); }
                    return;
                }
            }
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) { os.write(bytes); }
        }
    }

    /**
     * GET /environment —— environment-v1 唯一环境契约（与新引擎同结构、同序列化实现）。
     * 阶段 2：支持 {@code ?provider=<id>} 指定环境构件；未指定时按输入自动选（体素优先）。
     */
    static class EnvironmentHandler implements HttpHandler {
        @Override public void handle(HttpExchange exchange) throws IOException {
            String provider = queryParam(exchange.getRequestURI().getRawQuery(), "provider");
            if (provider != null && EnvironmentRegistry.isKnown(provider)) {
                envProvider = provider;
            }
            byte[] bytes = EnvironmentContract.toJson(JSON, envSpec())
                    .toString().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json;charset=UTF-8");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) { os.write(bytes); }
        }
    }

    /** 阶段 2：旧引擎的最小构件清单，只暴露环境构件与三种渲染器。 */
    static class EnvComponentsHandler implements HttpHandler {
        @Override public void handle(HttpExchange exchange) throws IOException {
            ObjectNode root = JSON.createObjectNode();
            root.put("ok", true);
            String id = currentEnvId();
            ObjectNode current = root.putObject("current");
            current.put("environment", id);
            current.put("environmentVersion", EnvironmentRegistry.versionOf(id) == null
                    ? "" : EnvironmentRegistry.versionOf(id));
            root.put("selection", "components:env=" + id);
            ObjectNode options = root.putObject("options");
            ArrayNode envs = options.putArray("environment");
            for (String eid : EnvironmentRegistry.ids()) {
                ObjectNode n = envs.addObject();
                n.put("id", eid);
                n.put("version", EnvironmentRegistry.versionOf(eid) == null
                        ? "" : EnvironmentRegistry.versionOf(eid));
                n.put("description", EnvironmentRegistry.descriptionOf(eid));
                n.putArray("requires");
            }
            ArrayNode rends = options.putArray("environmentRenderers");
            addRendererOpt(rends, "bim-glb", "BIM glTF 真实模型", "读取 building.glb，视觉保真最高");
            addRendererOpt(rends, "procedural", "Java 程序化几何", "用契约 solids 拼 BufferGeometry");
            addRendererOpt(rends, "grid2d", "俯视调试网格", "只画 obstacles / exits");
            addRendererOpt(rends, "blender-glb", "Blender 外观模型", "读取 /models/three_story_building.glb，失败自动回退程序化几何");
            addRendererOpt(rends, "teaching-glb", "Blender 教学楼（精细）", "读取 /models/teaching_building.glb（含内墙/楼梯/出口分组），按 C 剖切隐藏外壳");
            root.put("componentsLimited", true);
            root.put("restartRequired", false);
            root.put("environmentReadOnly", true);
            root.put("note", "旧引擎 MASON 是一体化 SimState：仅支持环境构件（只读视图），fire/smoke/agents 不可切换");
            sendJsonBytes(exchange, root);
        }
    }

    /** 阶段 2：旧引擎只处理 {@code {"env":"<id>"}}；事务性替换环境契约，仿真状态保留。 */
    static class EnvReconfigureHandler implements HttpHandler {
        @Override public void handle(HttpExchange exchange) throws IOException {
            ObjectNode resp = JSON.createObjectNode();
            if (!"POST".equals(exchange.getRequestMethod())) {
                resp.put("ok", false).put("error", "POST required");
                sendJsonBytes(exchange, resp);
                return;
            }
            String env = null;
            try {
                JsonNode body = JSON.readTree(readBody(exchange));
                if (body != null && body.get("env") != null && !body.get("env").isNull()) {
                    env = body.get("env").asText();
                }
            } catch (Exception e) {
                resp.put("ok", false).put("error", "JSON 解析失败: " + e.getMessage());
                sendJsonBytes(exchange, resp);
                return;
            }
            if (env == null || env.isEmpty()) {
                resp.put("ok", false).put("error", "旧引擎只支持环境构件，请提供 env 字段");
                sendJsonBytes(exchange, resp);
                return;
            }
            if (!EnvironmentRegistry.isKnown(env)) {
                resp.put("ok", false).put("code", "MOD-001")
                        .put("error", "environment provider not found: " + env);
                sendJsonBytes(exchange, resp);
                return;
            }
            String prev = envProvider;
            envProvider = env;
            try {
                EnvironmentSpec spec = buildEnvironment(env);
                environment = spec;
                envCachedProvider = env;
                resp.put("ok", true);
                ObjectNode cur = resp.putObject("current");
                cur.put("environment", env);
                cur.put("environmentVersion", EnvironmentRegistry.versionOf(env) == null
                        ? "" : EnvironmentRegistry.versionOf(env));
                resp.put("environmentSource", spec.source);
                resp.put("passabilityHash", spec.passabilityHash);
                resp.put("note", "环境构件已切换（只读视图，仿真状态保留）");
            } catch (RuntimeException e) {
                envProvider = prev;
                resp.put("ok", false).put("code", "ENV-001").put("error", String.valueOf(e.getMessage()));
            }
            sendJsonBytes(exchange, resp);
        }
    }

    private static void addRendererOpt(ArrayNode arr, String id, String label, String note) {
        ObjectNode n = arr.addObject();
        n.put("id", id);
        n.put("label", label);
        n.put("description", note);
    }

    private static String currentEnvId() {
        if (environment != null && environment.componentId != null
                && !environment.componentId.isEmpty()) return environment.componentId;
        return envProvider != null ? envProvider : EnvironmentRegistry.LEGACY_DEFAULT_ID;
    }

    private static void sendJsonBytes(HttpExchange ex, ObjectNode node) throws IOException {
        byte[] bytes = node.toString().getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json;charset=UTF-8");
        ex.sendResponseHeaders(200, bytes.length);
        try (OutputStream os = ex.getResponseBody()) { os.write(bytes); }
    }

    private static byte[] readBody(HttpExchange ex) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        try (InputStream in = ex.getRequestBody()) {
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        }
        return bos.toByteArray();
    }

    private static String queryParam(String raw, String key) {
        if (raw == null || raw.isEmpty()) return null;
        for (String part : raw.split("&")) {
            int p = part.indexOf('=');
            if (p > 0 && part.substring(0, p).equals(key)) {
                try {
                    return URLDecoder.decode(part.substring(p + 1), StandardCharsets.UTF_8.name());
                } catch (Exception e) {
                    return part.substring(p + 1);
                }
            }
        }
        return null;
    }

    /** 地图切换（simple / building）或构件变更都会让契约重建。 */
    private static EnvironmentSpec envSpec() {
        String wanted = envProvider;
        if (model == null) {
            return buildEnvironment(wanted);
        }
        if (environment == null
                || !java.util.Objects.equals(envCachedProvider, wanted)
                || environment.nx != model.gridWidth
                || environment.ny != model.gridHeight
                || environment.nz != model.gridDepth
                || Math.abs(environment.cellSizeM - model.deltaX) > 1e-9) {
            environment = buildEnvironment(wanted);
            envCachedProvider = wanted;
        }
        return environment;
    }

    /** 把老引擎的 3D 体素模型映射成环境构件的最小输入（不改动 SimState）。 */
    private static ScenarioConfig legacyConfig() {
        ScenarioConfig c = new ScenarioConfig();
        c.building = new ScenarioConfig.Building();
        c.grid = new ScenarioConfig.Grid();
        if (model != null) {
            c.grid.nx = model.gridWidth;
            c.grid.ny = model.gridHeight;
            c.grid.cellSizeM = model.deltaX > 0.0 ? model.deltaX : 0.5;
            if (model.exits != null) {
                int i = 0;
                for (int[] e : model.exits) {
                    ScenarioConfig.Exit x = new ScenarioConfig.Exit();
                    x.exitId = "legacy-exit-" + (i++);
                    x.enabled = true;
                    x.cells = new ArrayList<int[]>();
                    x.cells.add(new int[]{e[0], e[1]});
                    c.exits.add(x);
                }
            }
            c.inputHash = voxelHash();
        }
        c.normalize();
        return c;
    }

    /** 阶段 2：环境契约改由注册表生成，三个 provider 在旧引擎同样可用。 */
    private static EnvironmentSpec buildEnvironment(String wanted) {
        EnvironmentInput in = new EnvironmentInput(legacyConfig(), null, null,
                EnvironmentSpec.defaultBimDir());
        String id = wanted != null ? wanted : EnvironmentRegistry.LEGACY_DEFAULT_ID;
        if (!EnvironmentRegistry.isKnown(id)) id = EnvironmentRegistry.LEGACY_DEFAULT_ID;
        EnvironmentSpec s;
        try {
            s = EnvironmentRegistry.describe(id, in);
        } catch (ConfigException e) {
            s = EnvironmentSpec.create("bim-voxel", in.bimDir);
            s.warnings.add("环境构件装配失败：" + e.render() + "；已降级为空契约");
        }
        s.componentId = id;
        s.componentVersion = EnvironmentRegistry.versionOf(id) == null
                ? "" : EnvironmentRegistry.versionOf(id);
        if (model != null) s.nz = model.gridDepth;
        s.checkScale();
        return s;
    }

    private static String voxelHash() {
        try {
            Path p = Paths.get("ifc_output", "voxel_grid.voxel");
            if (!Files.isRegularFile(p)) return "";
            byte[] d = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(Files.readAllBytes(p));
            StringBuilder sb = new StringBuilder(d.length * 2);
            for (byte b : d) {
                sb.append(Character.forDigit((b >>> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    // ★ 零长度响应必须关闭响应流, 否则 JDK HttpServer 客户端永远收不到响应
    private static void respondOk(HttpExchange exchange) throws IOException {
        exchange.sendResponseHeaders(200, 0);
        exchange.getResponseBody().close();
    }

    // ===== /smokeVolume: 输出扁平化3D浓度场+温度场 (供前端体积渲染) =====
    // 降采样取 max + 按模拟时间缓存 + gzip, 避免大载荷拖垮轮询
    // 支持 ?stride=N 参数: 简单房间用1(全分辨率), 大楼用2/4(控制载荷)
    static class SmokeVolumeHandler implements HttpHandler {
        private static double cachedTime = -1;
        private static int cachedStride = -1;
        private static byte[] cachedBody = null;

        @Override public void handle(HttpExchange exchange) throws IOException {
            // 解析 stride 参数
            String query = exchange.getRequestURI().getQuery();
            int stride = 2;
            if (query != null && query.contains("stride=")) {
                try {
                    stride = Integer.parseInt(query.substring(query.indexOf("stride=") + 7).split("&")[0]);
                    if (stride < 1) stride = 1;
                    if (stride > 8) stride = 8;
                } catch (Exception e) { /* 默认2 */ }
            }
            double t = model.currentTime;
            if (cachedBody == null || cachedTime != t || cachedStride != stride) {
                cachedBody = buildSmokeVolumeJson(stride).getBytes(StandardCharsets.UTF_8);
                cachedTime = t;
                cachedStride = stride;
            }
            byte[] bytes = cachedBody;
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            String ae = exchange.getRequestHeaders().getFirst("Accept-Encoding");
            if (ae != null && ae.toLowerCase().contains("gzip")) {
                ByteArrayOutputStream bos = new ByteArrayOutputStream(bytes.length / 3);
                try (GZIPOutputStream gz = new GZIPOutputStream(bos)) { gz.write(bytes); }
                byte[] gzBytes = bos.toByteArray();
                if (gzBytes.length < bytes.length) {
                    exchange.getResponseHeaders().set("Content-Encoding", "gzip");
                    exchange.sendResponseHeaders(200, gzBytes.length);
                    try (OutputStream os = exchange.getResponseBody()) { os.write(gzBytes); }
                    return;
                }
            }
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) { os.write(bytes); }
        }

        private static String buildSmokeVolumeJson(int stride) {
            int w = model.gridWidth, h = model.gridHeight, d = model.gridDepth;
            int dw = (w + stride - 1) / stride;
            int dh = (h + stride - 1) / stride;
            int dd = (d + stride - 1) / stride;
            double[][][] C = model.smokeGrid.field;
            double[][][] T = model.fireGrid.field;
            int[][][] inside = model.insideGrid.field;
            float[] smoke = new float[dw * dh * dd];
            float[] temp = new float[dw * dh * dd];
            int idx = 0;
            for (int z = 0; z < d; z += stride) {
                for (int y = 0; y < h; y += stride) {
                    for (int x = 0; x < w; x += stride) {
                        float sMax = 0f, tMax = (float) FireEscape.T_AMBIENT;
                        boolean anyInside = false;
                        for (int k = 0; k < stride && z + k < d; k++) {
                            int zz = z + k;
                            for (int j = 0; j < stride && y + j < h; j++) {
                                int yy = y + j;
                                double[] cx = C[x][yy];
                                double[] tx = T[x][yy];
                                int[] ix = inside[x][yy];
                                for (int i = 0; i < stride && x + i < w; i++) {
                                    if (ix[zz] == 1) anyInside = true;
                                    double s = cx[zz];
                                    double t2 = tx[zz];
                                    if (s > sMax) sMax = (float) s;
                                    if (t2 > tMax) tMax = (float) t2;
                                }
                            }
                        }
                        if (!anyInside) { sMax = 0f; tMax = (float) FireEscape.T_AMBIENT; }
                        smoke[idx] = sMax;
                        temp[idx] = tMax;
                        idx++;
                    }
                }
            }
            StringBuilder sb = new StringBuilder(200 + idx * 24);
            sb.append("{\"width\":").append(w).append(",\"height\":").append(h).append(",\"depth\":").append(d)
              .append(",\"stride\":").append(stride)
              .append(",\"smoke\":[");
            for (int i = 0; i < idx; i++) {
                if (i > 0) sb.append(',');
                sb.append(Math.round(smoke[i] * 100.0) / 100.0);
            }
            sb.append("],\"temp\":[");
            for (int i = 0; i < idx; i++) {
                if (i > 0) sb.append(',');
                sb.append(Math.round(temp[i] * 10.0) / 10.0);
            }
            sb.append("]}");
            return sb.toString();
        }
    }

    static class CommandHandler implements HttpHandler {
        @Override public void handle(HttpExchange exchange) throws IOException {
            if ("POST".equals(exchange.getRequestMethod())) {
                String body = readRequestBody(exchange.getRequestBody());
                String cmd = body.startsWith("cmd=") ? body.substring(4) : null;
                if (cmd != null) {
                    if (cmd.startsWith("speed_")) { int mult = Integer.parseInt(cmd.substring(6)); setSpeed(mult); respondOk(exchange); return; }
                    switch (cmd) {
                        case "start": noFireMode = false; resetModel(); startAutoStep(); break;
                        case "pause": stopAutoStep(); break;
                        case "resume": startAutoStep(); break;
                        case "step": stopAutoStep(); model.schedule.step(model); tickAnalyst(); break;
                        case "reset": noFireMode = false; resetModel(); break;
                        case "togglePersons": model.showPersons = !model.showPersons; break;
                        case "map_simple":
                            model.mapMode = "simple";
                            resetModel();
                            System.out.println("[Map] 切换到简单矩形房间");
                            break;
                        case "map_building":
                            model.mapMode = "building";
                            resetModel();
                            System.out.println("[Map] 切换到BIM大楼模型");
                            break;
                        case "noFire":
                            noFireMode = true;
                            boolean wasRunning = autoStepRunning;
                            if (wasRunning) stopAutoStep();
                            initModel();
                            if (wasRunning) startAutoStep();
                            System.out.println("[Mode] 无火模式已开启（仅观察人员行为）");
                            break;
                    }
                }
            }
            respondOk(exchange);
        }
        private String readRequestBody(InputStream is) throws IOException {
            ByteArrayOutputStream result = new ByteArrayOutputStream();
            byte[] buf = new byte[1024]; int len;
            while ((len = is.read(buf)) != -1) result.write(buf,0,len);
            return result.toString(StandardCharsets.UTF_8.name());
        }
    }

    static class ListMapsHandler implements HttpHandler {
        @Override public void handle(HttpExchange exchange) throws IOException {
            File[] files = new File(".").listFiles((d,n)->n.endsWith(".map"));
            StringBuilder json = new StringBuilder("{\"maps\":[");
            if (files != null) { for (int i=0; i<files.length; i++) { if (i>0) json.append(","); json.append("\"").append(escapeJson(files[i].getName())).append("\""); } }
            json.append("]}");
            byte[] bytes = json.toString().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type","application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) { os.write(bytes); }
        }
        private String escapeJson(String s) { return s.replace("\\","\\\\").replace("\"","\\\""); }
    }

    static class LoadMapHandler implements HttpHandler {
        @Override public void handle(HttpExchange exchange) throws IOException {
            String query = exchange.getRequestURI().getQuery();
            if (query==null || !query.startsWith("name=")) { exchange.sendResponseHeaders(400,-1); return; }
            String mapName = URLDecoder.decode(query.substring(5), "UTF-8");
            try { loadMapFile(mapName); respondOk(exchange); } catch (Exception e) { e.printStackTrace(); exchange.sendResponseHeaders(500,-1); }
        }
    }

    static class SaveMapHandler implements HttpHandler {
        @Override public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equals(exchange.getRequestMethod())) { exchange.sendResponseHeaders(405,-1); return; }
            String body = readRequestBody(exchange.getRequestBody());
            String name = null;
            for (String pair : body.split("&")) {
                int eq = pair.indexOf('=');
                if (eq < 0) continue;
                String key = URLDecoder.decode(pair.substring(0,eq), "UTF-8");
                String val = URLDecoder.decode(pair.substring(eq+1), "UTF-8");
                if ("name".equals(key)) name = val;
            }
            if (name == null) name = "custom.map";
            if (!name.endsWith(".map")) name += ".map";
            int[][] obstacles = new int[model.gridWidth][model.gridHeight];
            for (int i=0; i<model.gridWidth; i++) for (int j=0; j<model.gridHeight; j++) obstacles[i][j] = model.obstacleGrid.get(i,j,0);
            saveMapFile(name, obstacles);
            respondOk(exchange);
        }
        private String readRequestBody(InputStream is) throws IOException {
            ByteArrayOutputStream result = new ByteArrayOutputStream();
            byte[] buf = new byte[1024]; int len;
            while ((len = is.read(buf)) != -1) result.write(buf,0,len);
            return result.toString(StandardCharsets.UTF_8.name());
        }
    }

    static class UploadMapImageHandler implements HttpHandler {
        @Override public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equals(exchange.getRequestMethod())) { exchange.sendResponseHeaders(405,-1); return; }
            String body = readRequestBody(exchange.getRequestBody());
            String imageData = null; int threshold = 128;
            try {
                String[] parts = body.split(",");
                for (String part : parts) {
                    if (part.contains("\"imageData\"")) {
                        int start = part.indexOf(":")+1; int end = part.lastIndexOf("\"");
                        if (end<0) end=part.length();
                        imageData = part.substring(start,end).trim();
                        if (imageData.startsWith("\"") && imageData.endsWith("\"")) imageData = imageData.substring(1, imageData.length()-1);
                    } else if (part.contains("\"threshold\"")) {
                        String val = part.substring(part.indexOf(":")+1).trim();
                        threshold = Integer.parseInt(val);
                    }
                }
            } catch (Exception e) { e.printStackTrace(); exchange.sendResponseHeaders(400,-1); return; }
            if (imageData == null || imageData.isEmpty()) { exchange.sendResponseHeaders(400,-1); return; }
            try {
                byte[] imageBytes = Base64.getDecoder().decode(imageData);
                ByteArrayInputStream bais = new ByteArrayInputStream(imageBytes);
                BufferedImage original = ImageIO.read(bais);
                if (original == null) throw new IOException("无法解码图片");
                BufferedImage scaled = new BufferedImage(model.gridWidth, model.gridHeight, BufferedImage.TYPE_BYTE_GRAY);
                Graphics2D g = scaled.createGraphics();
                g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                g.drawImage(original, 0, 0, model.gridWidth, model.gridHeight, null);
                g.dispose();
                int[][] obstacles = new int[model.gridWidth][model.gridHeight];
                for (int x=0; x<model.gridWidth; x++) for (int y=0; y<model.gridHeight; y++) { int rgb = scaled.getRGB(x,y); int gray = (rgb >> 16) & 0xFF; obstacles[x][y] = (gray < threshold) ? 1 : 0; }
                customObstacles = obstacles; customInside = null; customFireSources = null;
                resetModel();
                String response = "{\"status\":\"ok\",\"width\":"+model.gridWidth+",\"height\":"+model.gridHeight+"}";
                exchange.getResponseHeaders().set("Content-Type","application/json");
                exchange.sendResponseHeaders(200, response.length());
                try (OutputStream os = exchange.getResponseBody()) { os.write(response.getBytes(StandardCharsets.UTF_8)); }
            } catch (Exception e) { e.printStackTrace(); exchange.sendResponseHeaders(500,-1); }
        }
        private String readRequestBody(InputStream is) throws IOException {
            ByteArrayOutputStream result = new ByteArrayOutputStream();
            byte[] buf = new byte[1024]; int len;
            while ((len = is.read(buf)) != -1) result.write(buf,0,len);
            return result.toString(StandardCharsets.UTF_8.name());
        }
    }

    static class SetBoundaryHandler implements HttpHandler {
        @Override public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equals(exchange.getRequestMethod())) { exchange.sendResponseHeaders(405,-1); return; }
            String body = readRequestBody(exchange.getRequestBody());
            List<int[]> points = new ArrayList<>();
            try {
                String json = body.trim();
                int start = json.indexOf("["); int end = json.lastIndexOf("]");
                if (start<0 || end<0) throw new Exception("Invalid format");
                String arrayStr = json.substring(start, end+1);
                String[] entries = arrayStr.split("\\],\\[");
                for (String entry : entries) {
                    entry = entry.replace("[","").replace("]","");
                    String[] coords = entry.split(",");
                    if (coords.length == 2) { int x = Integer.parseInt(coords[0].trim()); int y = Integer.parseInt(coords[1].trim()); points.add(new int[]{x,y}); }
                }
            } catch (Exception e) { e.printStackTrace(); exchange.sendResponseHeaders(400,-1); return; }
            if (points.size() < 3) { exchange.sendResponseHeaders(400,-1); return; }
            fillInsideFromPolygon(points);
            respondOk(exchange);
        }
        private String readRequestBody(InputStream is) throws IOException {
            ByteArrayOutputStream result = new ByteArrayOutputStream();
            byte[] buf = new byte[1024]; int len;
            while ((len = is.read(buf)) != -1) result.write(buf,0,len);
            return result.toString(StandardCharsets.UTF_8.name());
        }
    }

    static class SetFireSourcesHandler implements HttpHandler {
        @Override public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equals(exchange.getRequestMethod())) { exchange.sendResponseHeaders(405,-1); return; }
            String body = readRequestBody(exchange.getRequestBody());
            List<int[]> sources = new ArrayList<>();
            try {
                String json = body.trim();
                int start = json.indexOf("["); int end = json.lastIndexOf("]");
                if (start<0 || end<0) throw new Exception("Invalid format");
                String arrayStr = json.substring(start, end+1);
                String[] entries = arrayStr.split("\\],\\[");
                for (String entry : entries) {
                    entry = entry.replace("[","").replace("]","");
                    String[] coords = entry.split(",");
                    if (coords.length == 2) { int x = Integer.parseInt(coords[0].trim()); int y = Integer.parseInt(coords[1].trim()); sources.add(new int[]{x,y}); }
                }
            } catch (Exception e) { e.printStackTrace(); exchange.sendResponseHeaders(400,-1); return; }
            List<int[]> valid = new ArrayList<>();
            for (int[] p : sources) {
                // 方案C修复: 火源z不再写死0(可能在地下/楼板下), 改为找该列最低室内格
                int zf = model.findLowestInteriorZ(p[0], p[1]);
                if (zf >= 0) valid.add(new int[]{p[0], p[1], zf});
            }
            customFireSources = valid.isEmpty()? null : valid;
            resetModel();
            respondOk(exchange);
        }
        private String readRequestBody(InputStream is) throws IOException {
            ByteArrayOutputStream result = new ByteArrayOutputStream();
            byte[] buf = new byte[1024]; int len;
            while ((len = is.read(buf)) != -1) result.write(buf,0,len);
            return result.toString(StandardCharsets.UTF_8.name());
        }
    }

    private static String buildStateJson() {
        StringBuilder sb = new StringBuilder();
        sb.append("{");
        sb.append("\"step\":").append(model.schedule.getSteps()).append(",");
        sb.append("\"currentTime\":").append(model.currentTime).append(",");
        sb.append("\"active\":").append(model.getActivePersonCount()).append(",");
        sb.append("\"deadFire\":").append(model.getDeadByFire()).append(",");
        sb.append("\"deadSmoke\":").append(model.getDeadBySmoke()).append(",");
        sb.append("\"escaped\":").append(model.getEscapedCount()).append(",");
        sb.append("\"total\":").append(model.personCount).append(",");
        sb.append("\"width\":").append(model.gridWidth).append(",");
        sb.append("\"height\":").append(model.gridHeight).append(",");
        sb.append("\"depth\":").append(model.gridDepth).append(",");

        // ★ 网格数据压缩: stride=2 (x,y 各降采样一半) + 数值取整, 载荷从 ~12MB 降到 ~1.5MB
        int stride = 2;
        sb.append("\"stride\":").append(stride).append(",");

        sb.append("\"fire\":[");
        for (int z=0; z<model.gridDepth; z++) {
            if (z>0) sb.append(",");
            sb.append("[");
            int ix=0;
            for (int i=0; i<model.gridWidth; i+=stride) {
                if (ix>0) sb.append(",");
                sb.append("[");
                int iy=0;
                for (int j=0; j<model.gridHeight; j+=stride) {
                    if (iy>0) sb.append(",");
                    double val = model.fireGrid.get(i, j, z);
                    if (model.obstacleGrid.get(i, j, z) == 1 || model.insideGrid.get(i, j, z) == 0) val = FireEscape.T_AMBIENT;
                    sb.append(((double)((long)(val*10.0)))/10.0);
                    iy++;
                }
                sb.append("]");
                ix++;
            }
            sb.append("]");
        }
        sb.append("],");

        sb.append("\"smoke\":[");
        for (int z=0; z<model.gridDepth; z++) {
            if (z>0) sb.append(",");
            sb.append("[");
            int ix=0;
            for (int i=0; i<model.gridWidth; i+=stride) {
                if (ix>0) sb.append(",");
                sb.append("[");
                int iy=0;
                for (int j=0; j<model.gridHeight; j+=stride) {
                    if (iy>0) sb.append(",");
                    double val = model.smokeGrid.get(i, j, z);
                    if (model.obstacleGrid.get(i, j, z) == 1 || model.insideGrid.get(i, j, z) == 0) val = 0.0;
                    // 方案A修复: 0.01 精度 + 四舍五入, 低浓度烟可见
                    sb.append(Math.round(val*100.0)/100.0);
                    iy++;
                }
                sb.append("]");
                ix++;
            }
            sb.append("]");
        }
        sb.append("],");

        sb.append("\"obstacle\":[");
        for (int z=0; z<model.gridDepth; z++) {
            if (z>0) sb.append(",");
            sb.append("[");
            int ix=0;
            for (int i=0; i<model.gridWidth; i+=stride) {
                if (ix>0) sb.append(",");
                sb.append("[");
                int iy=0;
                for (int j=0; j<model.gridHeight; j+=stride) {
                    if (iy>0) sb.append(",");
                    int val = model.obstacleGrid.get(i, j, z);
                    // 2x2 块取最大(墙/楼梯/出口不丢失)
                    if (i+1 < model.gridWidth) val = Math.max(val, model.obstacleGrid.get(i+1, j, z));
                    if (j+1 < model.gridHeight) val = Math.max(val, model.obstacleGrid.get(i, j+1, z));
                    if (i+1 < model.gridWidth && j+1 < model.gridHeight) val = Math.max(val, model.obstacleGrid.get(i+1, j+1, z));
                    sb.append(val);
                    iy++;
                }
                sb.append("]");
                ix++;
            }
            sb.append("]");
        }
        sb.append("],");

        sb.append("\"inside\":[");
        for (int z=0; z<model.gridDepth; z++) {
            if (z>0) sb.append(",");
            sb.append("[");
            int ix=0;
            for (int i=0; i<model.gridWidth; i+=stride) {
                if (ix>0) sb.append(",");
                sb.append("[");
                int iy=0;
                for (int j=0; j<model.gridHeight; j+=stride) {
                    if (iy>0) sb.append(",");
                    int val = model.insideGrid.get(i, j, z);
                    if (i+1 < model.gridWidth) val = Math.max(val, model.insideGrid.get(i+1, j, z));
                    if (j+1 < model.gridHeight) val = Math.max(val, model.insideGrid.get(i, j+1, z));
                    if (i+1 < model.gridWidth && j+1 < model.gridHeight) val = Math.max(val, model.insideGrid.get(i+1, j+1, z));
                    sb.append(val);
                    iy++;
                }
                sb.append("]");
                ix++;
            }
            sb.append("]");
        }
        sb.append("],");

        sb.append("\"fireSources\":[");
        boolean firstSrc=true;
        int srcIdx=0;
        for (int[] p : model.fireSourcePositions) {
            if (!firstSrc) sb.append(",");
            double hr = srcIdx < model.fireSourceHeatRelease.length ? model.fireSourceHeatRelease[srcIdx] : 0.0;
            double fh = srcIdx < model.fireSourceFlameHeight.length ? model.fireSourceFlameHeight[srcIdx] : 0.0;
            double pr = srcIdx < model.fireSourcePlumeRadius.length ? model.fireSourcePlumeRadius[srcIdx] : 0.0;
            sb.append("{\"x\":").append(p[0]).append(",\"y\":").append(p[1]).append(",\"z\":").append(p[2])
              .append(",\"heatRelease\":").append(hr)
              .append(",\"flameHeight\":").append(fh)
              .append(",\"plumeRadius\":").append(pr).append("}");
            firstSrc=false;
            srcIdx++;
        }
        sb.append("],");
        sb.append("\"fireSourceCount\":").append(model.fireSourcePositions.size()).append(",");

        // ★ 出口位置（供小地图绘制绿色出口标记）
        sb.append("\"exits\":[");
        boolean firstExit=true;
        for (int[] p : model.exits) {
            if (!firstExit) sb.append(",");
            sb.append("{\"x\":").append(p[0]).append(",\"y\":").append(p[1]).append(",\"z\":").append(p[2]).append("}");
            firstExit=false;
        }
        sb.append("],");

        // Floor-slab z indices: prefer the Java-side auto-detected (and neighbour-merged) floorSlabs
        // from loadFromVoxel; fall back to server-side detection only if empty.
        sb.append("\"floorSlabs\":[");
        java.util.List<Integer> slabs = model.semanticInfo.floorSlabs;
        if (slabs == null || slabs.isEmpty()) {
            slabs = new ArrayList<>();
            for (int z = 0; z < model.gridDepth; z++) {
                int wallCount = 0;
                for (int i = 0; i < model.gridWidth; i++)
                    for (int j = 0; j < model.gridHeight; j++)
                        if (model.obstacleGrid.get(i, j, z) == 1) wallCount++;
                if (wallCount > model.gridWidth * model.gridHeight * 0.4) slabs.add(z);
            }
        }
        for (int i = 0; i < slabs.size(); i++) {
            if (i > 0) sb.append(",");
            sb.append(slabs.get(i));
        }
        sb.append("],");

        // ★ 坐标系统参数：统一由 /environment 契约派生，服务端不再另写一套数字
        EnvironmentSpec env = envSpec();
        sb.append("\"voxelSize\":").append(env.cellSizeM).append(",");
        sb.append("\"originOffset\":[")
                .append(env.originOffset[0]).append(",")
                .append(env.originOffset[1]).append(",")
                .append(env.originOffset[2]).append("],");

        if (model.showPersons) {
            sb.append("\"persons\":[");
            StringBuilder ids = new StringBuilder();
            boolean first=true;
            for (int pi=0; pi<model.persons.length; pi++) {
                Person p = model.persons[pi];
                if (p!=null && p.alive && !p.escaped) {
                    if (!first) sb.append(",");
                    sb.append("[").append(p.getX()).append(",").append(p.getY()).append(",").append(p.getZ()).append("]");
                    if (ids.length() > 0) ids.append(",");
                    ids.append("\"p").append(pi).append("\"");
                    first=false;
                }
            }
            sb.append("],\"personIds\":[").append(ids).append("]");
        } else {
            sb.append("\"persons\":[],\"personIds\":[]");
        }
        sb.append("}");
        return sb.toString();
    }

    private void loadHtmlContent() throws IOException {
        // 查找顺序统一交给 com.masonfire.server.WebAssets（与主入口 SimHttpServer 同一套）：
        // -Dfireescape.webpage → classpath /com/masonfire/server/ → classpath 根 → 工作目录副本。
        // 本类原先自己维护一份顺序、且只认 classpath 根，页面在 88348f0a 收敛后必然找不到。
        htmlContent = com.masonfire.server.WebAssets.loadText("fireescape.html");
    }
    private String readFile(File f) throws IOException { try (FileInputStream fis = new FileInputStream(f)) { return readStream(fis); } }
    private String readStream(InputStream is) throws IOException {
        ByteArrayOutputStream result = new ByteArrayOutputStream();
        byte[] buf = new byte[8192]; int len;
        while ((len = is.read(buf)) != -1) result.write(buf,0,len);
        return result.toString(StandardCharsets.UTF_8.name());
    }

    // ================================================================
    // ★ 一键启动模块（Launcher） + 内嵌 BIMBridge
    // ================================================================

    /**
     * 静态内部类：BIMBridge（替代外部独立类，防止找不到类编译报错）
     */
    public static class BIMBridge {
        public static void runPythonBIMProcessor(String pythonPath, String scriptPath, String inputIfc, String outputDir)
                throws IOException, InterruptedException {
            ProcessBuilder pb;
            if (inputIfc != null && !inputIfc.isEmpty()) {
                pb = new ProcessBuilder(pythonPath, scriptPath, "--input", inputIfc, "--output", outputDir);
            } else {
                // 针对测试模式，没有输入文件时传入 --test
                pb = new ProcessBuilder(pythonPath, scriptPath, "--test", "--output", outputDir);
            }
            pb.redirectErrorStream(true);
            System.out.println("[BIMBridge] 正在调用 Python 脚本...");
            Process process = pb.start();
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    System.out.println("[Python] " + line);
                }
            }
            int exitCode = process.waitFor();
            if (exitCode != 0) {
                throw new IOException("BIM 处理失败，退出码: " + exitCode);
            }
            System.out.println("[BIMBridge] Python 执行成功！");
        }
    }

    /**
     * 一键启动：自动检测体素文件 → 启动仿真 → 启动 HTTP 服务器 → 打开浏览器
     */
    public static void launch() {
        System.out.println("========================================");
        System.out.println("  🔥 火灾逃生仿真系统 - 一键启动");
        System.out.println("========================================");
        try {
            FireEscape sim = new FireEscape(System.currentTimeMillis());
            FireEscapeHttpServer server = new FireEscapeHttpServer(sim);
            server.start();
            Thread.sleep(500);
            if (autoOpenBrowser) {
                openBrowser("http://localhost:" + serverPort);
            }
            System.out.println("========================================");
            System.out.println("  ✅ 启动完成！");
            System.out.println("  🌐 访问地址: http://localhost:" + serverPort);
            System.out.println("  按 Ctrl+C 停止服务");
            System.out.println("========================================");
            Thread.currentThread().join();
        } catch (Exception e) {
            System.err.println("❌ 启动失败: " + e.getMessage());
            e.printStackTrace();
            System.exit(1);
        }
    }

    /**
     * 带 BIM 处理的一键启动：先调用 Python 处理 IFC，再启动仿真
     */
    public static void launchWithBIM(String ifcPath, String outputDir) {
        System.out.println("========================================");
        System.out.println("  🔥 火灾逃生仿真系统 - BIM 模式启动");
        System.out.println("========================================");
        System.out.println("📐 IFC 文件: " + ifcPath);
        System.out.println("📂 输出目录: " + outputDir);
        try {
            System.out.println("\n[1/4] 正在调用 Python BIM 处理模块...");
            String pythonPath = "python";
            String scriptPath = "project_root/bim_processor/run.py";
            BIMBridge.runPythonBIMProcessor(pythonPath, scriptPath, ifcPath, outputDir);
            System.out.println("✅ BIM 处理完成");

            System.out.println("\n[2/4] 正在初始化仿真引擎...");
            FireEscape sim = new FireEscape(System.currentTimeMillis());

            System.out.println("\n[3/4] 正在启动 Web 服务器...");
            FireEscapeHttpServer server = new FireEscapeHttpServer(sim);
            server.start();
            System.out.println("✅ Web 服务器已启动");

            Thread.sleep(500);
            if (autoOpenBrowser) {
                System.out.println("\n[4/4] 正在打开浏览器...");
                openBrowser("http://localhost:" + serverPort);
            }
            System.out.println("\n========================================");
            System.out.println("  ✅ BIM 模式启动完成！");
            System.out.println("  🌐 访问地址: http://localhost:" + serverPort);
            System.out.println("  按 Ctrl+C 停止服务");
            System.out.println("========================================");
            Thread.currentThread().join();
        } catch (Exception e) {
            System.err.println("❌ 启动失败: " + e.getMessage());
            e.printStackTrace();
            System.exit(1);
        }
    }

    /**
     * 用测试数据一键启动（3 层迷宫）
     */
    public static void launchWithTestData() {
        System.out.println("========================================");
        System.out.println("  🔥 火灾逃生仿真系统 - 测试模式");
        System.out.println("========================================");
        try {
            File voxelFile = new File("test_output/voxel_grid.voxel");
            if (!voxelFile.exists()) {
                System.out.println("[INFO] 未找到测试体素数据，尝试自动生成...");
                try {
                    String pythonPath = "python";
                    String scriptPath = "project_root/bim_processor/run.py";
                    // 调用内部类产生测试数据
                    BIMBridge.runPythonBIMProcessor(pythonPath, scriptPath, null, "test_output");
                } catch (Exception e) {
                    System.out.println("[WARN] 自动生成失败，请手动运行: ");
                    System.out.println("  cd project_root/bim_processor");
                    System.out.println("  python run.py --test --output ../../test_output --voxel-size 0.5");
                }
            }
            launch();
        } catch (Exception e) {
            System.err.println("❌ 启动失败: " + e.getMessage());
            e.printStackTrace();
        }
    }

    /**
     * 自动打开浏览器
     */
    private static void openBrowser(String url) {
        System.out.println("🌐 正在打开浏览器: " + url);
        try {
            if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
                Desktop.getDesktop().browse(new URI(url));
                return;
            }
        } catch (Exception e) {}
        try {
            String os = System.getProperty("os.name").toLowerCase();
            Runtime rt = Runtime.getRuntime();
            if (os.contains("win")) {
                rt.exec("rundll32 url.dll,FileProtocolHandler " + url);
            } else if (os.contains("mac")) {
                rt.exec("open " + url);
            } else if (os.contains("nix") || os.contains("nux")) {
                rt.exec("xdg-open " + url);
            }
        } catch (Exception e) {
            System.out.println("[WARN] 无法自动打开浏览器，请手动访问: " + url);
        }
    }

    public static void setPort(int port) { serverPort = port; }
    public static void setAutoOpenBrowser(boolean enable) { autoOpenBrowser = enable; }

    public static void main(String[] args) throws IOException {
        String mode = "normal";
        String ifcPath = null;
        String outputDir = "test_output";
        int port = 8080;
        boolean noBrowser = false;

        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--test": mode = "test"; break;
                case "--bim":
                    mode = "bim";
                    if (i + 1 < args.length) { ifcPath = args[++i]; }
                    break;
                case "--output":
                    if (i + 1 < args.length) { outputDir = args[++i]; }
                    break;
                case "--port":
                    if (i + 1 < args.length) { port = Integer.parseInt(args[++i]); }
                    break;
                case "--no-browser": noBrowser = true; break;
                case "--help":
                case "-h": printHelp(); return;
            }
        }
        setPort(port);
        setAutoOpenBrowser(!noBrowser);

        switch (mode) {
            case "test": launchWithTestData(); break;
            case "bim":
                if (ifcPath == null) {
                    System.err.println("❌ --bim 模式需要指定 IFC 文件路径");
                    printHelp(); System.exit(1);
                }
                launchWithBIM(ifcPath, outputDir); break;
            default: launch(); break;
        }
    }

    private static void printHelp() {
        System.out.println("火灾逃生仿真系统 - 启动参数");
        System.out.println();
        System.out.println("用法: java sim.app.fireescape.FireEscapeHttpServer [选项]");
        System.out.println();
        System.out.println("选项:");
        System.out.println("  --test              测试模式（用 3 层迷宫测试数据）");
        System.out.println("  --bim <ifc路径>     BIM 模式（先处理 IFC 再启动）");
        System.out.println("  --output <目录>     BIM 输出目录（默认: test_output）");
        System.out.println("  --port <端口>       HTTP 服务器端口（默认: 8080）");
        System.out.println("  --no-browser        不自动打开浏览器");
        System.out.println("  -h, --help          显示帮助信息");
        System.out.println();
        System.out.println("示例:");
        System.out.println("  # 普通启动（自动检测体素文件）");
        System.out.println("  java sim.app.fireescape.FireEscapeHttpServer");
        System.out.println();
        System.out.println("  # 测试模式");
        System.out.println("  java sim.app.fireescape.FireEscapeHttpServer --test");
        System.out.println();
        System.out.println("  # BIM 模式，指定 IFC 文件");
        System.out.println("  java sim.app.fireescape.FireEscapeHttpServer --bim 一号办公楼.ifc");
        System.out.println();
        System.out.println("  # 指定端口，不打开浏览器");
        System.out.println("  java sim.app.fireescape.FireEscapeHttpServer --port 9090 --no-browser");
    }
}
