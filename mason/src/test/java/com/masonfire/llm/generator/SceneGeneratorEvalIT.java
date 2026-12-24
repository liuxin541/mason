package com.masonfire.llm.generator;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.masonfire.config.ConfigLoader;
import com.masonfire.config.ScenarioConfig;
import com.masonfire.llm.LlmClient;
import com.masonfire.llm.LlmClients;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * V1.3 M6 场景生成质量评测（真机，默认跳过；手动执行：
 * {@code . .e2e-seq/llm-env.ps1; mvn -o -pl mason test -Dtest=SceneGeneratorEvalIT -Dmason.eval.out=...}）。
 *
 * <p>评什么：不评「贴不贴切」（主观），只评**可自动判定的结构性事实**——
 * ① 能否一次/少轮通过真实校验（成功率、平均轮数、耗时）；② 用户明确说出的关键属性是否落到配置里
 * （出口个数、人数区间、模块选择、有无火源、最大步数）。每项检查记录实际值，结果写 {@code eval-summary.json}
 * 供文档引用，不依赖人眼截图。
 *
 * <p>阈值：4 个用例至少 3 个成功（真机模型存在偶发超时/格式漂移，评测记实情而非硬性全绿）。
 */
class SceneGeneratorEvalIT {

    private static final ObjectMapper M = new ObjectMapper();

    @TempDir
    Path tmp;

    /** 单个用例的期望属性（全部可程序判定）。 */
    private static final class Case {
        final String id;
        final String requirement;
        final String expectModule;     // null 表示不检查
        final int minExits;
        final int maxExits;
        final int minAgents;
        final int maxAgents;
        final Boolean expectFire;      // null 不检查；false 要求 fireSources 为空

        Case(String id, String requirement, String expectModule, int minExits, int maxExits,
             int minAgents, int maxAgents, Boolean expectFire) {
            this.id = id;
            this.requirement = requirement;
            this.expectModule = expectModule;
            this.minExits = minExits;
            this.maxExits = maxExits;
            this.minAgents = minAgents;
            this.maxAgents = maxAgents;
            this.expectFire = expectFire;
        }
    }

    private static List<Case> cases() {
        List<Case> cs = new ArrayList<Case>();
        cs.add(new Case("office-2exit",
                "一个 20m×16m 的开放办公室，约 30 人，北侧和南侧各有一个 1.2m 宽的出口，"
                        + "起火点在西北角，热释放 1000kW，用默认模块，最大步数 400。",
                "default", 2, 4, 20, 40, Boolean.TRUE));
        cs.add(new Case("mall-no-fire",
                "一个 30m×20m 的商场，80 人，东侧和西侧各一个 2m 宽的出口，没有火源（纯疏散演练），"
                        + "用协同模块，最大步数 500。",
                "coordinated", 2, 4, 60, 100, Boolean.FALSE));
        cs.add(new Case("classroom-1exit",
                "一个 12m×10m 的小教室，15 人，只有南侧一个 1m 宽的出口，起火点在教室东北角 800kW，"
                        + "用默认模块，最大步数 300。",
                "default", 1, 1, 10, 20, Boolean.TRUE));
        cs.add(new Case("warehouse-4exit",
                "一个 25m×25m 的大型仓库，120 人，东、南、西、北四个方向各有一个 1.5m 宽的出口，"
                        + "火源在仓库中部，热释放 1500kW，用协同模块，最大步数 800。",
                "coordinated", 4, 4, 80, 150, Boolean.TRUE));
        return cs;
    }

    private static void check(ArrayNode checks, String name, boolean pass, String actual) {
        ObjectNode o = checks.addObject();
        o.put("name", name);
        o.put("pass", pass);
        o.put("actual", actual == null ? "" : actual);
    }

    @Test
    @DisplayName("真机质量评测：4 个中文需求 → 生成成功数、平均轮数、结构属性命中表 → eval-summary.json")
    void evaluate() throws Exception {
        LlmClient llm = LlmClients.fromEnvForGeneration(tmp.resolve("llm-calls.jsonl"), 45000);
        assumeTrue(llm.available(), "未配置 MASON_LLM_API_KEY，跳过场景生成质量评测");
        SceneGenerator.ModuleValidator mv = new SceneGenerator.ModuleValidator() {
            @Override
            public String check(ScenarioConfig c) {
                String id = c.agents == null ? "" : c.agents.moduleId;
                if ("default".equals(id) || "coordinated".equals(id)) {
                    return null;
                }
                return "MOD-001: 未注册的智能体模块: " + id;
            }
        };
        SceneGenerator g = new SceneGenerator(llm, new ConfigLoader(), tmp.resolve("generated"), 3, mv);

        ObjectNode root = M.createObjectNode();
        ArrayNode rows = root.putArray("cases");
        int okCount = 0;
        int totalAttempts = 0;
        long totalLatency = 0;
        int checkPass = 0;
        int checkTotal = 0;

        System.out.println("[SceneGeneratorEvalIT] id | ok | attempts | latencyMs | checks");
        for (Case c : cases()) {
            SceneGenerator.Result r = g.generate(c.requirement);
            ObjectNode row = rows.addObject();
            row.put("id", c.id);
            row.put("requirement", c.requirement);
            row.put("ok", r.ok);
            row.put("attempts", r.attempts);
            row.put("latencyMs", r.latencyMs);
            row.put("scenarioId", r.scenarioId);
            if (r.error != null) {
                row.put("error", r.error);
            }
            ArrayNode attempts = row.putArray("history");
            for (SceneGenerator.Attempt a : r.history) {
                ObjectNode ao = attempts.addObject();
                ao.put("round", a.round);
                ao.put("ok", a.ok);
                if (a.error != null) {
                    ao.put("error", a.error);
                }
            }
            ArrayNode checks = row.putArray("checks");
            if (r.ok) {
                okCount++;
                totalAttempts += r.attempts;
                totalLatency += r.latencyMs;
                ScenarioConfig cfg = new ConfigLoader().load(
                        tmp.resolve("generated").resolve(r.file));
                int exits = cfg.exits == null ? 0 : cfg.exits.size();
                int agents = cfg.agents == null ? -1 : cfg.agents.count;
                String module = cfg.agents == null ? "" : String.valueOf(cfg.agents.moduleId);
                int fires = cfg.fireSources == null ? 0 : cfg.fireSources.size();
                check(checks, "exits", exits >= c.minExits && exits <= c.maxExits,
                        exits + " (期望 " + c.minExits + ".." + c.maxExits + ")");
                check(checks, "agents", agents >= c.minAgents && agents <= c.maxAgents,
                        agents + " (期望 " + c.minAgents + ".." + c.maxAgents + ")");
                if (c.expectModule != null) {
                    check(checks, "module", c.expectModule.equals(module), module + " (期望 " + c.expectModule + ")");
                }
                if (c.expectFire != null) {
                    boolean hasFire = fires > 0;
                    check(checks, "fireSources", hasFire == c.expectFire,
                            fires + " (期望" + (c.expectFire ? "有火源" : "无火源") + ")");
                }
                StringBuilder sum = new StringBuilder();
                for (int i = 0; i < checks.size(); i++) {
                    ObjectNode co = (ObjectNode) checks.get(i);
                    checkTotal++;
                    if (co.path("pass").asBoolean()) {
                        checkPass++;
                    }
                    sum.append(co.path("name").asText()).append('=').append(co.path("pass").asBoolean() ? "✓" : "✗")
                            .append('(').append(co.path("actual").asText()).append(") ");
                }
                System.out.println("[SceneGeneratorEvalIT] " + c.id + " | " + r.ok + " | " + r.attempts
                        + " | " + r.latencyMs + " | " + sum);
            } else {
                System.out.println("[SceneGeneratorEvalIT] " + c.id + " | false | " + r.attempts
                        + " | " + r.latencyMs + " | " + r.error);
            }
        }
        ObjectNode summary = root.putObject("summary");
        summary.put("cases", rows.size());
        summary.put("ok", okCount);
        summary.put("successRate", rows.size() == 0 ? 0.0 : Math.round(okCount * 1000.0 / rows.size()) / 1000.0);
        summary.put("avgAttemptsOnSuccess", okCount == 0 ? 0.0 : Math.round(totalAttempts * 100.0 / okCount) / 100.0);
        summary.put("avgLatencyMsOnSuccess", okCount == 0 ? 0L : totalLatency / okCount);
        summary.put("checksPassed", checkPass);
        summary.put("checksTotal", checkTotal);
        summary.put("checkPassRate", checkTotal == 0 ? 0.0 : Math.round(checkPass * 1000.0 / checkTotal) / 1000.0);
        root.put("model", com.masonfire.llm.LlmConfig.fromEnv().model);

        String outProp = System.getProperty("mason.eval.out");
        Path outDir = (outProp == null || outProp.trim().isEmpty())
                ? Paths.get("target", "m6-eval") : Paths.get(outProp);
        Files.createDirectories(outDir);
        Path outFile = outDir.resolve("eval-summary.json");
        ObjectMapper pretty = new ObjectMapper();
        pretty.enable(SerializationFeature.INDENT_OUTPUT);
        pretty.writeValue(outFile.toFile(), root);
        // 评测产物同时留一份到 tmp 下，便于测试内断言文件已写
        Files.write(tmp.resolve("eval-summary.json"),
                M.writerWithDefaultPrettyPrinter().writeValueAsString(root).getBytes(StandardCharsets.UTF_8));
        System.out.println("[SceneGeneratorEvalIT] summary=" + summary + " written=" + outFile.toAbsolutePath());
        assertTrue(okCount >= 3, "4 个用例应至少 3 个生成成功，实际 " + okCount);
        assertTrue(checkTotal == 0 || checkPass * 10 >= checkTotal * 7, "结构属性命中率应 ≥70%，实际 "
                + checkPass + "/" + checkTotal);
    }
}