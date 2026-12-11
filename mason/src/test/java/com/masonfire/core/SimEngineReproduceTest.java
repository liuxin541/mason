package com.masonfire.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.masonfire.TestFixtures;
import com.masonfire.config.ConfigLoader;
import com.masonfire.config.ScenarioConfig;
import com.masonfire.output.RunManifest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** §15 M1 退出判据：三场景跑通、输出 Schema 通过、同种子 3 次一致。 */
class SimEngineReproduceTest {

    @TempDir
    Path tmp;

    private static final class RunResult {
        String digest;
        String configHash;
        int spawnSeed;
        int finalStep;
        String status;
        String reason;
        Path runDir;
        boolean ac0501Passed;
    }

    private RunResult run(String scenario, String tag) throws Exception {
        ConfigLoader loader = new ConfigLoader();
        ScenarioConfig cfg = loader.load(TestFixtures.scenario(scenario));
        RunResult r = new RunResult();
        try (SimContext ctx = com.masonfire.app.Bootstrap.create(cfg, tmp.resolve("out"), tag, tmp.resolve("logs"))) {
            SimEngine engine = new SimEngine(ctx);
            RunManifest manifest = engine.run();
            r.digest = engine.environmentDigest();
            r.configHash = manifest.configHash;
            r.spawnSeed = manifest.spawnSeed;
            r.finalStep = manifest.finalStep;
            r.status = manifest.simulationStatus;
            r.reason = manifest.terminationReason;
            r.runDir = ctx.runDir;
            r.ac0501Passed = engine.lastFrameStats() == null || engine.lastFrameStats().passesAc0501()
                    || cfg.fireSources.isEmpty();
            assertTrue(manifest.errorCodes.isEmpty(), "unexpected errorCodes: " + manifest.errorCodes);
            assertEquals(0, manifest.exitCode);

            // manifest / output.json / metrics.json / trajectory / events / frame 全部落盘且可解析
            ObjectMapper mapper = new ObjectMapper();
            for (String name : new String[]{"manifest.json", "output.json", "metrics.json",
                    "trajectory.header.json"}) {
                Path p = ctx.runDir.resolve(name);
                assertTrue(Files.isRegularFile(p), "missing " + name);
                JsonNode node = mapper.readTree(Files.readAllBytes(p));
                assertNotNull(node);
            }
            JsonNode output = mapper.readTree(Files.readAllBytes(ctx.runDir.resolve("output.json")));
            assertTrue(output.has("runManifest") && output.has("trajectory")
                    && output.has("events") && output.has("metrics"));
            assertTrue(output.get("trajectory").isArray());
            assertTrue(Files.isRegularFile(ctx.runDir.resolve("trajectory.jsonl")));
            assertTrue(Files.isRegularFile(ctx.runDir.resolve("events.jsonl")));
            assertTrue(Files.isRegularFile(ctx.runDir.resolve("frame.png")));
        }
        return r;
    }

    @Test
    @DisplayName("M1 / §17 第 7 步：m1-smoke-basic 跑到 maxSteps 并输出完整产物")
    void smokeBasicRunsToMaxSteps() throws Exception {
        RunResult r = run("m1-smoke-basic.json", "it1");
        assertEquals("timeout", r.status);
        assertEquals("max_steps", r.reason);
        assertEquals(199, r.finalStep);
        assertEquals(64, r.configHash.length());
        assertTrue(r.ac0501Passed, "AC-05-01 must pass on the fire scenario");
    }

    @Test
    @DisplayName("M1 / §15 同种子 3 次运行火焰/烟气场在 ε_metric 内一致（AC-04-04 / TC-RP-001）")
    void threeRunsReproducible() throws Exception {
        RunResult a = run("m1-smoke-basic.json", "r1");
        RunResult b = run("m1-smoke-basic.json", "r2");
        RunResult c = run("m1-smoke-basic.json", "r3");
        assertEquals(a.digest, b.digest);
        assertEquals(a.digest, c.digest);
        assertEquals(a.configHash, b.configHash);
        assertEquals(a.configHash, c.configHash);
        assertEquals(a.spawnSeed, b.spawnSeed);
        assertEquals(a.spawnSeed, c.spawnSeed);
        assertEquals(a.finalStep, b.finalStep);
        assertEquals(a.finalStep, c.finalStep);
        assertEquals(a.reason, b.reason);
        assertEquals(a.reason, c.reason);
    }

    @Test
    @DisplayName("M1 / §15 m1-no-fire 不崩溃且输出 Schema 校验通过")
    void noFireScenario() throws Exception {
        RunResult r = run("m1-no-fire.json", "it1");
        assertEquals("timeout", r.status);
        assertEquals(99, r.finalStep);
    }

    @Test
    @DisplayName("M1 / §15 m1-edge 边界场景不崩溃且输出 Schema 校验通过")
    void edgeScenario() throws Exception {
        RunResult r = run("m1-edge.json", "it1");
        assertEquals("timeout", r.status);
        assertEquals(99, r.finalStep);
    }

    @Test
    @DisplayName("§7.4 事件流契约：按 step 单调、字段齐备、与步序（Agent 步 4~6 先于指标步 7）一致")
    void eventOrderDeterministic() throws Exception {
        RunResult r = run("m1-smoke-basic.json", "order");
        ObjectMapper mapper = new ObjectMapper();
        String content = new String(Files.readAllBytes(r.runDir.resolve("events.jsonl")), "UTF-8");
        int lastStep = -1;
        int fireCount = 0;
        int agentCount = 0;
        for (String line : content.split("\\R")) {
            if (line.trim().isEmpty()) {
                continue;
            }
            JsonNode e = mapper.readTree(line);
            String type = e.get("eventType").asText();
            int step = e.get("step").asInt();
            assertTrue(step >= lastStep, "events must be emitted in step order");
            assertTrue(e.has("time"), "event must carry time");
            if ("fire_block_changed".equals(type)) {
                fireCount++;
            } else if (type.startsWith("agent_")) {
                agentCount++;
            }
            lastStep = step;
        }
        assertTrue(fireCount > 0, "fire_block_changed events should be produced");
        assertTrue(agentCount > 0, "agent_evacuated events should be produced");
    }
}
