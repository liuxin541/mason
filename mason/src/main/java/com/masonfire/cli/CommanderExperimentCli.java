package com.masonfire.cli;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.masonfire.agent.AgentModuleRegistry;
import com.masonfire.config.ConfigLoader;
import com.masonfire.config.ScenarioConfig;
import com.masonfire.experiment.CommanderExperiment;
import com.masonfire.experiment.CommanderExperiment.ArmResult;
import com.masonfire.llm.LlmClient;
import com.masonfire.llm.LlmClients;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * V1.3 M4：三臂对照实验的命令行入口（{@code none | heuristic | llm}）。
 *
 * <p>为什么 CLI 放在 {@code cli} 而不是 {@code experiment}：{@code --module} 覆盖需要查
 * {@link AgentModuleRegistry} 拿到模块版本，而 {@code experiment} 属于内核包，分层守卫
 * （{@code LayerBoundaryTest}）禁止内核反向依赖领域包 {@code agent}。实验本体
 * （{@link CommanderExperiment#runArm}）保持零领域依赖，入口留在应用层。
 *
 * <pre>
 * java -cp "target/classes;target/dependency/*" com.masonfire.cli.CommanderExperimentCli \
 *      --scenario scenarios/m1/m1-coordinated.json --out runs/commander-experiment \
 *      --arms none,heuristic,llm --every 10 [--module coordinated] [--max-steps 900] [--replay llm-calls.jsonl]
 * </pre>
 */
public final class CommanderExperimentCli {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private CommanderExperimentCli() {
    }

    public static void main(String[] args) throws Exception {
        Map<String, String> a = parseArgs(args);
        if (a.containsKey("help") || a.containsKey("h")) {
            System.out.println("用法: CommanderExperiment --scenario <json> --out <dir> [--arms none,heuristic,llm] "
                    + "[--every 10] [--module <id>] [--max-steps N] [--replay <llm-calls.jsonl>]");
            return;
        }
        Path scenario = Paths.get(a.containsKey("scenario") ? a.get("scenario") : "scenarios/m1/m1-coordinated.json");
        Path outDir = Paths.get(a.containsKey("out") ? a.get("out") : "runs/commander-experiment");
        String armsStr = a.containsKey("arms") ? a.get("arms") : "none,heuristic,llm";
        int every = Integer.parseInt(a.containsKey("every") ? a.get("every") : "10");
        String module = a.get("module");
        String maxSteps = a.get("max-steps");
        String replay = a.get("replay");
        if (!Files.isRegularFile(scenario)) {
            System.err.println("场景文件不存在: " + scenario.toAbsolutePath());
            System.exit(2);
        }
        Files.createDirectories(outDir);

        // 覆盖模块 / maxSteps：改写场景 JSON 到 outDir 下的临时配置，再走 ConfigLoader（同一套校验与哈希）
        Path cfgPath = scenario;
        if ((module != null && !module.isEmpty()) || (maxSteps != null && !maxSteps.isEmpty())) {
            JsonNode tree = MAPPER.readTree(scenario.toFile());
            if (tree instanceof ObjectNode) {
                ObjectNode root = (ObjectNode) tree;
                if (module != null && !module.isEmpty()) {
                    ObjectNode agents = root.has("agents") && root.get("agents").isObject()
                            ? (ObjectNode) root.get("agents") : root.putObject("agents");
                    agents.put("moduleId", module);
                    String ver = AgentModuleRegistry.versionOf(module);
                    if (ver != null) {
                        agents.put("moduleVersion", ver);
                    }
                }
                if (maxSteps != null && !maxSteps.isEmpty()) {
                    ObjectNode sim = root.has("simulation") && root.get("simulation").isObject()
                            ? (ObjectNode) root.get("simulation") : root.putObject("simulation");
                    sim.put("maxSteps", Integer.parseInt(maxSteps));
                }
                cfgPath = outDir.resolve("experiment-config.json");
                MAPPER.writerWithDefaultPrettyPrinter().writeValue(cfgPath.toFile(), root);
            }
        }
        ScenarioConfig cfg = new ConfigLoader().load(cfgPath);
        Path outRoot = outDir.resolve("runs");
        Path logDir = outDir.resolve("logs");

        List<String> arms = new ArrayList<String>();
        for (String s : armsStr.split(",")) {
            if (!s.trim().isEmpty()) {
                arms.add(s.trim().toLowerCase());
            }
        }

        // LLM 客户端：--replay 优先；否则 fromEnv 录制到 <out>/llm-calls.jsonl
        LlmClient llm = null;
        String llmSource = "llm";
        if (arms.contains("llm")) {
            if (replay != null && !replay.isEmpty()) {
                llm = LlmClients.replay(Paths.get(replay));
                llmSource = "replay";
            } else {
                llm = LlmClients.fromEnv(outDir.resolve("llm-calls.jsonl"));
                if (!llm.available()) {
                    System.err.println("llm 臂需要模型：未检测到环境变量 MASON_LLM_API_KEY（或已设为 off）。"
                            + "可先用 --arms none,heuristic，或带 --replay <llm-calls.jsonl> 回放。");
                    System.exit(3);
                }
            }
        }

        Map<String, ArmResult> results = new LinkedHashMap<String, ArmResult>();
        for (String arm : arms) {
            ArmResult r;
            if ("llm".equals(arm)) {
                r = CommanderExperiment.runArm(cfg, outRoot, logDir, "llm", every, llm, llmSource);
            } else {
                r = CommanderExperiment.runArm(cfg, outRoot, logDir, arm, every, null, arm);
            }
            results.put(arm, r);
        }

        Path summary = outDir.resolve("commander-summary.json");
        writeSummary(summary, scenario, cfg, every, results);
        printTable(scenario, cfg, every, results, summary);
    }

    private static void writeSummary(Path summary, Path scenario, ScenarioConfig cfg, int every,
                                     Map<String, ArmResult> results) throws Exception {
        ObjectNode root = MAPPER.createObjectNode();
        root.put("scenario", scenario.toString());
        root.put("scenarioId", cfg.scenarioId);
        root.put("configHash", cfg.configHash);
        root.put("module", cfg.agents == null ? "" : String.valueOf(cfg.agents.moduleId));
        root.put("everySteps", every);
        ObjectNode armsNode = root.putObject("arms");
        for (Map.Entry<String, ArmResult> e : results.entrySet()) {
            armsNode.set(e.getKey(), e.getValue().toJson());
        }
        ObjectNode cmp = root.putObject("deltaVsNone");
        ArmResult base = results.get("none");
        if (base != null) {
            for (Map.Entry<String, ArmResult> e : results.entrySet()) {
                if ("none".equals(e.getKey())) {
                    continue;
                }
                ArmResult r = e.getValue();
                ObjectNode d = cmp.putObject(e.getKey());
                d.put("evacuated", r.evacuated - base.evacuated);
                d.put("incapacitated", r.incapacitated - base.incapacitated);
                d.put("stuck", r.stuck - base.stuck);
                d.put("activeAtEnd", r.activeAtEnd - base.activeAtEnd);
                d.put("evacFinishTimeSec", round3(r.evacFinishTimeSec - base.evacFinishTimeSec));
                d.put("totalReroutes", r.totalReroutes - base.totalReroutes);
                d.put("finalStep", r.finalStep - base.finalStep);
            }
        }
        Files.createDirectories(summary.getParent());
        ObjectMapper pretty = new ObjectMapper();
        pretty.enable(SerializationFeature.INDENT_OUTPUT);
        pretty.writeValue(summary.toFile(), root);
    }

    private static void printTable(Path scenario, ScenarioConfig cfg, int every,
                                   Map<String, ArmResult> results, Path summary) {
        System.out.println("场景: " + scenario + "  模块: " + (cfg.agents == null ? "" : cfg.agents.moduleId)
                + "  每 " + every + " 步决策一次");
        System.out.println(String.format("%-10s %-8s %-9s %6s %8s %6s %5s %6s %9s %6s %6s %6s %7s",
                "arm", "status", "termination", "final", "evacSec", "evac", "incap", "stuck", "reroutes",
                "dec", "applied", "failed", "llmMs"));
        for (Map.Entry<String, ArmResult> e : results.entrySet()) {
            ArmResult r = e.getValue();
            System.out.println(String.format("%-10s %-8s %-9s %6d %8.2f %6d %5d %6d %9d %6d %6d %6d %7d",
                    r.arm, r.status, r.terminationReason, r.finalStep, r.evacFinishTimeSec,
                    r.evacuated, r.incapacitated, r.stuck, r.totalReroutes,
                    r.decisions, r.actionsApplied, r.actionsFailed, r.llmLatencyMs));
        }
        System.out.println("汇总已写入: " + summary.toAbsolutePath());
    }

    private static double round3(double v) {
        return Math.round(v * 1000.0) / 1000.0;
    }

    private static Map<String, String> parseArgs(String[] args) {
        Map<String, String> m = new LinkedHashMap<String, String>();
        for (int i = 0; i < args.length; i++) {
            String s = args[i];
            if (s.startsWith("--")) {
                String key = s.substring(2);
                if (i + 1 < args.length && !args[i + 1].startsWith("--")) {
                    m.put(key, args[++i]);
                } else {
                    m.put(key, "true");
                }
            }
        }
        return m;
    }
}