package com.masonfire.core;

import com.masonfire.TestFixtures;
import com.masonfire.config.ScenarioConfig;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 智能体模块选项的可追溯性（AC-M1-32）：面板勾选的参数必须能在 run 目录里被事后核对。
 *
 * <p>为什么不是 manifest 字段：{@code output-spec.schema.json} 的 runManifest 是
 * {@code additionalProperties=false} 的冻结契约，加字段要升 spec；实验记录不为此破坏冻结基线，
 * 改走旁挂 {@code agent-options.json}。
 */
class AgentOptionsTraceTest {

    @TempDir
    Path tmp;

    private ScenarioConfig cfg() {
        ScenarioConfig c = TestFixtures.config(10, 8, 0.0, "simplified-v1");
        ScenarioConfig.Exit e = new ScenarioConfig.Exit();
        e.exitId = "e1";
        e.width = 1.0;
        e.cells = new ArrayList<int[]>();
        e.cells.add(new int[]{9, 4});
        c.exits.add(e);
        c.simulation.maxSteps = 10;
        return c;
    }

    @Test
    @DisplayName("AC-M1-32a: 带选项重建 → run 目录落 agent-options.json，键值原样可读")
    void writesAgentOptionsSidecar() throws Exception {
        Map<String, String> opts = new LinkedHashMap<String, String>();
        opts.put("mason.perception.smokeAware", "false");
        opts.put("mason.perception.radiusCells", "6");

        SimContext ctx = com.masonfire.app.Bootstrap.create(cfg(), tmp.resolve("out"), "withopts",
                tmp.resolve("logs"), opts);
        Path sidecar = ctx.runDir.resolve("agent-options.json");
        assertTrue(Files.exists(sidecar), "带选项时应写旁挂文件");
        String json = new String(Files.readAllBytes(sidecar), StandardCharsets.UTF_8);
        assertTrue(json.contains("mason.perception.smokeAware"), json);
        assertTrue(json.contains("mason.perception.radiusCells"), json);
        assertTrue(json.contains("\"6\""), json);
        assertEquals(opts, ctx.agentOptions);
        ctx.close();
    }

    @Test
    @DisplayName("AC-M1-32b: 不带选项 → 不产生旁挂文件（不污染既有 run 目录）")
    void noSidecarWithoutOptions() throws Exception {
        SimContext ctx = com.masonfire.app.Bootstrap.create(cfg(), tmp.resolve("out"), "noopts", tmp.resolve("logs"));
        assertTrue(ctx.agentOptions.isEmpty());
        assertFalse(Files.exists(ctx.runDir.resolve("agent-options.json")));
        ctx.close();
    }
}
