package com.masonfire.analysis;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.masonfire.TestFixtures;
import com.masonfire.config.ScenarioConfig;
import com.masonfire.core.SimContext;
import com.masonfire.core.SimEngine;
import com.masonfire.output.RunManifest;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Map;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * FR-09 / PRD §9 指标字典落地：
 * 终态结束（AC-07-26）、evac_completion_time 口径（AC-07-30）、
 * 出口流量/拥堵/暴露/重选/失能/等待步数逐项非空。
 */
class MetricsCollectorTest {

    @TempDir
    Path tmp;

    private SimContext ctx(Consumer<ScenarioConfig> tweak) throws Exception {
        ScenarioConfig cfg = TestFixtures.config(12, 10, 0.0, "simplified-v1");
        cfg.agents.count = 2;
        cfg.agents.moduleId = "default";
        cfg.agents.moduleVersion = "0.3.2";
        cfg.agents.spawnMode = "explicit";
        cfg.agents.spawnCells = new ArrayList<int[]>();
        cfg.agents.spawnCells.add(new int[]{5, 5});
        cfg.agents.spawnCells.add(new int[]{6, 5});
        ScenarioConfig.Exit e = new ScenarioConfig.Exit();
        e.exitId = "e1";
        e.width = 1.0;
        e.cells = new ArrayList<int[]>();
        e.cells.add(new int[]{11, 5});
        cfg.exits.add(e);
        cfg.simulation.maxSteps = 400;
        if (tweak != null) {
            tweak.accept(cfg);
        }
        return com.masonfire.app.Bootstrap.create(cfg, tmp.resolve("out"), "m", tmp.resolve("logs"));
    }

    @Test
    @DisplayName("AC-07-26 / §9: 全部疏散 → complete+all_terminal，指标逐项非空")
    void allEvacuatedMetrics() throws Exception {
        try (SimContext ctx = ctx(null)) {
            RunManifest m = new SimEngine(ctx).run();
            assertEquals("complete", m.simulationStatus, "全终态须判为 complete");
            assertEquals("all_terminal", m.terminationReason, "§6.2.8 规则 1");

            JsonNode metrics = readMetrics(ctx);
            assertFalse(metrics.get("incomplete").asBoolean(), "全部疏散 ⇒ incomplete=false");
            assertTrue(metrics.get("evac_completion_time").isNumber(), "疏散完成时间须为数值");
            assertTrue(metrics.get("evac_completion_time").asDouble() > 0.0);

            JsonNode flow = metrics.get("exit_flow");
            assertTrue(flow.has("e1"), "exit_flow 须按 exitId 聚合");
            assertTrue(flow.get("e1").asDouble() > 0.0, "有人从 e1 疏散 ⇒ 流量 > 0");

            assertEquals(2, metrics.get("smoke_exposure").size(), "按 agentId 的暴露剂量");
            assertEquals(2, metrics.get("reroute_count").size(), "按 agentId 的重选次数");
            assertFalse(metrics.get("congestion_density").isNull(), "拥堵密度按 cell 聚合");
            assertEquals(0, metrics.get("incapacitated_count").asInt());
            assertEquals(0, metrics.get("stuck_agent_count").asInt());
            assertTrue(metrics.get("avg_waiting_steps").isNumber());

            assertTrue(countEvents(ctx, "agent_evacuated") == 2, "每名疏散 Agent 一条 agent_evacuated");
        }
    }

    @Test
    @DisplayName("AC-07-30: 超时未疏散 → evac_completion_time=null 且 incomplete=true")
    void timeoutMarksIncomplete() throws Exception {
        try (SimContext ctx = ctx(cfg -> cfg.simulation.maxSteps = 5)) {
            RunManifest m = new SimEngine(ctx).run();
            assertEquals("timeout", m.simulationStatus);

            JsonNode metrics = readMetrics(ctx);
            assertTrue(metrics.get("evac_completion_time").isNull(), "未完成须为 null");
            assertTrue(metrics.get("incomplete").asBoolean(), "未完成须标 incomplete");
        }
    }

    private JsonNode readMetrics(SimContext ctx) throws Exception {
        Path p = ctx.runDir.resolve("metrics.json");
        assertTrue(Files.isRegularFile(p), "metrics.json 必须落盘");
        return new ObjectMapper().readTree(p.toFile());
    }

    private int countEvents(SimContext ctx, String type) {
        int n = 0;
        for (Map<String, Object> row : ctx.runWriter.events()) {
            if (type.equals(row.get("eventType"))) {
                n++;
            }
        }
        return n;
    }

    @Test
    @DisplayName("§9: 无 Agent 的空场景 evac_completion_time=0")
    void emptyScenarioZero() throws Exception {
        try (SimContext ctx = ctx(cfg -> {
            cfg.agents.count = 0;
            cfg.agents.spawnCells = null;
        })) {
            RunManifest m = new SimEngine(ctx).run();
            assertEquals("complete", m.simulationStatus);
            assertEquals("empty_scenario", m.terminationReason);
            JsonNode metrics = readMetrics(ctx);
            assertNotNull(metrics.get("evac_completion_time"));
            assertEquals(0.0, metrics.get("evac_completion_time").asDouble(), 1e-12);
        }
    }
}
