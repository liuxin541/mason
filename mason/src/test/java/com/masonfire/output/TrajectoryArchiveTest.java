package com.masonfire.output;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.masonfire.TestFixtures;
import com.masonfire.config.ScenarioConfig;
import com.masonfire.core.SimContext;
import com.masonfire.core.SimEngine;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * §7.6 双重输出形态：{@code output.json#/trajectory} 与流式存档 {@code trajectory.jsonl}
 * 必须逐行等价，否则下游（Python 分析脚本 / 批量实验）会读到两套事实。
 */
class TrajectoryArchiveTest {

    @TempDir
    Path tmp;

    private SimContext tinyContext(Consumer<ScenarioConfig> tweak) throws Exception {
        ScenarioConfig cfg = TestFixtures.config(10, 10, 0.0, "simplified-v1");
        cfg.agents.count = 3;
        cfg.agents.moduleId = "default";
        cfg.agents.moduleVersion = "0.3.2";
        ScenarioConfig.Exit e = new ScenarioConfig.Exit();
        e.exitId = "e1";
        e.width = 1.0;
        e.cells = new ArrayList<int[]>();
        e.cells.add(new int[]{9, 5});
        cfg.exits.add(e);
        cfg.simulation.maxSteps = 40;
        if (tweak != null) {
            tweak.accept(cfg);
        }
        return com.masonfire.app.Bootstrap.create(cfg, tmp.resolve("out"), "traj", tmp.resolve("logs"));
    }

    @Test
    @DisplayName("§7.6 trajectory.jsonl 与 output.json#/trajectory 逐行等价且非空")
    void archiveMatchesOutputSpec() throws Exception {
        try (SimContext ctx = tinyContext(null)) {
            new SimEngine(ctx).run();

            Path outFile = ctx.runDir.resolve("output.json");
            Path jsonl = ctx.runDir.resolve("trajectory.jsonl");
            assertTrue(Files.isRegularFile(outFile));
            assertTrue(Files.isRegularFile(jsonl));

            JsonNode spec = new ObjectMapper().readTree(Files.readAllBytes(outFile));
            JsonNode specTraj = spec.get("trajectory");
            List<String> lines = Files.readAllLines(jsonl, StandardCharsets.UTF_8);
            assertFalse(lines.isEmpty(), "trajectory.jsonl 不得为空（流式存档必须落盘）");
            assertEquals(specTraj.size(), lines.size(), "两形态行数必须一致");

            ObjectMapper m = new ObjectMapper();
            for (int i = 0; i < lines.size(); i++) {
                JsonNode a = m.readTree(lines.get(i));
                JsonNode b = specTraj.get(i);
                assertEquals(b.get("agentId").asText(), a.get("agentId").asText(), "第 " + i + " 行 agentId");
                assertEquals(b.get("step").asInt(), a.get("step").asInt(), "第 " + i + " 行 step");
                assertEquals(b.get("cell").toString(), a.get("cell").toString(), "第 " + i + " 行 cell");
            }
        }
    }

    @Test
    @DisplayName("§7.4 流式存档保留救援队帧（rescue- 前缀不计入疏散统计）")
    void archiveKeepsRescueFrames() throws Exception {
        try (SimContext ctx = tinyContext(cfg -> {
            cfg.rescue.maxTeams = 1;
            cfg.rescue.startTime = 0.0;
            cfg.rescue.entryCell = new int[]{0, 0};
            cfg.rescue.searchRadius = 20;
            cfg.rescue.searchIntervalSteps = 1;
            cfg.rescue.guideDurationSteps = 10;
            cfg.rescue.spawnTimeoutSteps = 5;
        })) {
            new SimEngine(ctx).run();

            List<String> lines = Files.readAllLines(ctx.runDir.resolve("trajectory.jsonl"),
                    StandardCharsets.UTF_8);
            boolean hasRescue = lines.stream().anyMatch(l -> l.contains("\"rescue-"));
            assertTrue(hasRescue, "轨迹存档须包含 rescue- 帧");
        }
    }
}
