package com.masonfire.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.masonfire.TestFixtures;
import com.masonfire.agent.CoordinatedAgentModule;
import com.masonfire.config.ConfigLoader;
import com.masonfire.config.ScenarioConfig;
import com.masonfire.output.RunManifest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 指挥广播（guidance）的行为护栏（AC-M1-20 的模型层部分）。
 *
 * <p>两条断言构成一对：
 *
 * <ul>
 *   <li><b>协同模块采纳</b>：广播下全员获知被指定出口（{@code knownCount} 不低于无广播时），
 *       且 {@code guidanceAdopted > 0}——信息确实进了决策层；</li>
 *   <li><b>默认模块无感</b>：同一场景、同一种子，广播与不广播的轨迹逐字节相同。
 *       这是"不碰默认数值"的硬护栏：以后谁让 {@code default} 读 guidance，这条会立刻红。</li>
 * </ul>
 */
class GuidanceBroadcastTest {

    private static final ObjectMapper M = new ObjectMapper();
    private static final String SCENARIO = "m1-coordinated-open.json";
    /** 默认模块场景（{@code moduleId=default, moduleVersion=0.3.2}，64 agent / 200 步）。 */
    private static final String DEFAULT_SCENARIO = "m1-smoke-basic.json";

    @TempDir
    Path tmp;

    /** 跑一次，返回 manifest；{@code knownOut[0]} 回传协同模块的已知出口人数。 */
    private RunManifest run(String tag, int guidanceExit, long[] knownOut) throws Exception {
        ScenarioConfig cfg = new ConfigLoader().load(TestFixtures.scenario(SCENARIO));
        try (SimContext ctx = com.masonfire.app.Bootstrap.create(cfg, tmp.resolve("out"), tag, tmp.resolve("logs"))) {
            if (guidanceExit >= 0) {
                ctx.guidanceExit = guidanceExit;
                ctx.guidanceStep = 0;
                ctx.guidanceVersion = 1;
            }
            RunManifest m = new SimEngine(ctx).run();
            assertTrue(m.errorCodes.isEmpty(), "unexpected errorCodes: " + m.errorCodes);
            if (knownOut != null && ctx.agentModule instanceof CoordinatedAgentModule) {
                CoordinatedAgentModule cam = (CoordinatedAgentModule) ctx.agentModule;
                knownOut[0] = cam.knownCount();
                knownOut[1] = cam.guidanceAdopted();
                // 认知等级只读查询：合法 id 返回 0/1，未知 id 必须 -1 而不是抛异常
                assertEquals(-1, cam.knowledgeLevel("no-such-agent"));
                assertEquals(-1, cam.knowledgeLevel(null));
                assertEquals(-1, cam.knowledgeLevel("agent-x"));
                int lv = cam.knowledgeLevel("agent-0000");
                assertTrue(lv >= -1 && lv <= 1, "认知等级越界: " + lv);
            }
            return m;
        }
    }

    @Test
    @DisplayName("AC-M1-20a: 协同模块采纳指挥广播——全员获知被指定出口，且不劣于无广播")
    void coordinatedAdoptsGuidance() throws Exception {
        long[] none = new long[2];
        RunManifest noGuide = run("gd-none", -1, none);

        long[] guide = new long[2];
        RunManifest withGuide = run("gd-on", 2, guide);

        assertTrue(guide[1] > 0, "广播必须被写入知识层（guidanceAdopted>0），实际 " + guide[1]);
        assertTrue(guide[0] >= none[0],
                "广播后获知人数不应少于自然传播：" + guide[0] + " vs " + none[0]);
        assertTrue(guide[0] > 0, "广播后应有人获知出口，实际 " + guide[0]);
        // 两个 run 都完整跑完（广播不制造死锁/无解）
        assertFalse(noGuide.errorCodes.contains("SIM-002"));
        assertFalse(withGuide.errorCodes.contains("SIM-002"));
    }

    @Test
    @DisplayName("AC-M1-28: 广播的采纳/失效都留痕——封堵导致知识清空时写 guidance_invalidated")
    void guidanceEventsAreExplicit() throws Exception {
        ScenarioConfig cfg = new ConfigLoader().load(TestFixtures.scenario(SCENARIO));
        try (SimContext ctx = com.masonfire.app.Bootstrap.create(cfg, tmp.resolve("out"), "gd-events", tmp.resolve("logs"))) {
            ctx.guidanceExit = 2;
            ctx.guidanceStep = 0;
            ctx.guidanceVersion = 1;
            SimEngine engine = new SimEngine(ctx);
            engine.init();
            for (int i = 0; i < 6; i++) {
                engine.step();
            }
            // 模拟一次封堵（/blockExit 与设施关窗走同一收口）：出口集合变化 → 知识整体清空
            ctx.pendingExitChange = true;
            engine.step();
            engine.finalizeRun();

            JsonNode out = M.readTree(Files.readAllBytes(ctx.runDir.resolve("output.json")));
            int adopted = 0;
            int invalidated = 0;
            int cleared = 0;
            for (JsonNode ev : out.get("events")) {
                if (!"agent_reroute".equals(ev.path("eventType").asText())) continue;
                String reason = ev.path("reason").asText("");
                if ("guidance_adopted".equals(reason)) {
                    adopted++;
                    assertTrue(ev.path("agents").asInt() > 0, "采纳事件必须带人数");
                    assertEquals(2, ev.path("exit").asInt(), "采纳事件必须带被广播的出口");
                } else if ("guidance_invalidated".equals(reason)) {
                    invalidated++;
                    assertEquals("exit_set_changed", ev.path("cause").asText());
                    cleared = Math.max(cleared, ev.path("clearedAgents").asInt());
                }
            }
            assertTrue(adopted > 0, "广播写入知识时必须留 guidance_adopted 痕迹");
            assertEquals(1, invalidated, "封堵导致广播失效时必须且只留一条 guidance_invalidated");
            assertTrue(cleared > 0, "失效事件必须报出被清空的人数，实际 " + cleared);
        }
    }

    @Test
    @DisplayName("AC-M1-20b: 默认模块对指挥广播无感——同种子轨迹逐字节相同")
    void defaultModuleIgnoresGuidance() throws Exception {
        // 直接用钉死 default/0.3.2 的场景，避免在测试里改配置（改了就不是"默认模块原状"了）
        ScenarioConfig cfg = new ConfigLoader().load(TestFixtures.scenario(DEFAULT_SCENARIO));

        String h1 = runAndHash(cfg, "gd-def-none", -1);
        String h2 = runAndHash(cfg, "gd-def-on", 1);

        assertEquals(h1, h2, "default 模块的轨迹必须与是否广播无关（数值不变护栏）");
    }

    private String runAndHash(ScenarioConfig cfg, String tag, int guidanceExit) throws Exception {
        try (SimContext ctx = com.masonfire.app.Bootstrap.create(cfg, tmp.resolve("out"), tag, tmp.resolve("logs"))) {
            if (guidanceExit >= 0) {
                ctx.guidanceExit = guidanceExit;
                ctx.guidanceStep = 0;
                ctx.guidanceVersion = 1;
            }
            assertFalse(ctx.agentModule.consumesGuidance(), "default 模块不应消费指挥信息");
            new SimEngine(ctx).run();
            JsonNode output = M.readTree(Files.readAllBytes(ctx.runDir.resolve("output.json")));
            // 逐行规范化后排序再哈希：轨迹行的写出顺序不是契约，只有内容才是
            java.util.List<String> lines = new java.util.ArrayList<String>();
            for (JsonNode row : output.get("trajectory")) {
                lines.add(row.path("agentId").asText() + "|" + row.path("step").asInt() + "|"
                        + row.path("x").asDouble() + "|" + row.path("y").asDouble() + "|"
                        + row.path("state").asText());
            }
            java.util.Collections.sort(lines);
            String canon = String.join("\n", lines);
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(canon.getBytes(StandardCharsets.UTF_8)));
        }
    }
}
