package com.masonfire.llm.generator;

import com.masonfire.config.ConfigLoader;
import com.masonfire.config.ScenarioConfig;
import com.masonfire.llm.LlmClient;
import com.masonfire.llm.LlmClients;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * V1.3 M5 真机集成测试：用真实模型（环境变量 MASON_LLM_API_KEY）把一句中文需求生成成可加载场景。
 *
 * <p>默认跳过（未配置 key 时 assumeTrue 生效）；手动执行：
 * {@code . .e2e-seq/llm-env.ps1; mvn -o -pl mason test -Dtest=SceneGeneratorLiveIT}。
 * 调用会录制到 {@code <tmp>/llm-calls.jsonl}（tmp 目录，不入库）。
 */
class SceneGeneratorLiveIT {

    @TempDir
    Path tmp;

    @Test
    @DisplayName("真机：生成→校验→落盘，且产物能被 ConfigLoader 再次加载")
    void liveGenerate() throws Exception {
        LlmClient llm = LlmClients.fromEnvForGeneration(tmp.resolve("llm-calls.jsonl"), 45000);
        assumeTrue(llm.available(), "未配置 MASON_LLM_API_KEY，跳过真机场景生成测试");
        SceneGenerator g = new SceneGenerator(llm, new ConfigLoader(), tmp.resolve("generated"), 3, null);
        String requirement = "一个 20m×15m 的开放办公室，约 40 人，北侧和南侧各有一个 1.5m 宽的出口，"
                + "起火点在西北角，热释放速率 1500kW，人员使用协同疏散模块，最大步数 600。";
        SceneGenerator.Result r = g.generate(requirement);
        System.out.println("[SceneGeneratorLiveIT] ok=" + r.ok + " attempts=" + r.attempts
                + " latencyMs=" + r.latencyMs + " scenarioId=" + r.scenarioId + " error=" + r.error);
        for (SceneGenerator.Attempt a : r.history) {
            System.out.println("  round " + a.round + " ok=" + a.ok + " error=" + a.error);
        }
        assertTrue(r.ok, "真机生成应成功: " + r.error);
        assertTrue(r.attempts >= 1 && r.attempts <= 3);
        Path f = tmp.resolve("generated").resolve(r.file);
        assertTrue(Files.exists(f));
        ScenarioConfig cfg = new ConfigLoader().load(f);
        assertEquals(r.scenarioId, cfg.scenarioId);
        assertTrue(cfg.exits != null && cfg.exits.size() >= 1, "生成场景应有出口");
        assertTrue(cfg.agents != null && cfg.agents.count > 0, "生成场景应有人员");
        System.out.println("[SceneGeneratorLiveIT] grid=" + cfg.grid.nx + "x" + cfg.grid.ny
                + " agents=" + cfg.agents.count + " module=" + cfg.agents.moduleId
                + " exits=" + cfg.exits.size() + " fireSources=" + (cfg.fireSources == null ? 0 : cfg.fireSources.size()));
    }
}