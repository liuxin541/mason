package com.masonfire.llm.generator;

import com.masonfire.config.ConfigLoader;
import com.masonfire.config.ScenarioConfig;
import com.masonfire.llm.LlmClient;
import com.masonfire.llm.LlmException;
import com.masonfire.llm.LlmReply;
import com.masonfire.llm.LlmRequest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * V1.3 M5 {@link SceneGenerator} 单测：离线桩 LLM，不需要网络/密钥。
 *
 * <p>要测的核心是「生成 → 真实 ConfigLoader 校验 → 错误回喂 → 重试」闭环：
 * 模型输出是不可信文本，只有真过 schema/跨字段校验并落盘成功才算 ok；失败轮不写半成品。
 */
class SceneGeneratorTest {

    @TempDir
    Path tmp;

    /** 按队列返回内容或抛异常的桩模型，记录收到的请求。 */
    static final class StubLlm implements LlmClient {
        final List<LlmRequest> requests = new CopyOnWriteArrayList<LlmRequest>();
        final Queue<Object> queue = new ConcurrentLinkedQueue<Object>();
        private final boolean available;

        StubLlm() {
            this(true);
        }

        StubLlm(boolean available) {
            this.available = available;
        }

        @Override
        public boolean available() {
            return available;
        }

        @Override
        public LlmReply complete(LlmRequest req) throws LlmException {
            requests.add(req);
            Object next = queue.poll();
            if (next instanceof LlmException) {
                throw (LlmException) next;
            }
            if (next == null) {
                throw new LlmException("LLM-003", "桩没有更多预设回答");
            }
            return new LlmReply(String.valueOf(next), "stub-model", 3L, 10, 20);
        }
    }

    /** 最小可加载场景（20×12 格，两个贴墙出口，一个火源）。 */
    static String validJson(String scenarioId, String moduleId) {
        return "{\"scenarioId\":\"" + scenarioId + "\",\"schemaVersion\":\"1.0.0\","
                + "\"building\":{\"bimFormat\":\"json-geometry-v1\",\"origin\":[0,0,0],\"gridMax\":[500,500]},"
                + "\"grid\":{\"nx\":20,\"ny\":12,\"cellSizeM\":0.5},"
                + "\"fireSources\":[{\"startTime\":0.0,\"heatReleaseRate\":1000.0,\"cell\":[10,6]}],"
                + "\"fire\":{\"fireBlockThreshold\":0.5,\"spreadRate\":1.0},"
                + "\"smoke\":{\"model\":\"simplified-v1\",\"diffusionCoeff\":0.2,\"decayRate\":0.001,\"smokeYield\":0.1,\"maxConcentration\":1000000.0},"
                + "\"agents\":{\"count\":5,\"seed\":7,\"moduleId\":\"" + moduleId + "\",\"spawnMode\":\"random\"},"
                + "\"exits\":[{\"exitId\":\"exit-north\",\"width\":1.2,\"enabled\":true,\"cells\":[[5,0]]},"
                + "{\"exitId\":\"exit-south\",\"width\":1.2,\"enabled\":true,\"cells\":[[15,11]]}],"
                + "\"simulation\":{\"maxSteps\":200,\"maxTime\":1200.0,\"timeStep\":0.1,\"maxExits\":20,\"flowfieldMemoryBudgetMB\":100,\"agentMemoryBudgetMB\":50},"
                + "\"outputs\":{\"metrics\":[],\"trajectoryInterval\":1.0,\"exitFlowWindowSeconds\":10.0,\"logInfoSampleRate\":1.0}}";
    }

    private SceneGenerator gen(StubLlm llm, int rounds, SceneGenerator.ModuleValidator mv) throws Exception {
        return new SceneGenerator(llm, new ConfigLoader(), tmp.resolve("generated"), rounds, mv);
    }

    @Test
    @DisplayName("首轮即通过：剥掉代码围栏与前后废话 → 校验通过 → 落盘且可被 ConfigLoader 再加载")
    void okFirstRound() throws Exception {
        StubLlm llm = new StubLlm();
        llm.queue.add("好的，配置如下：\n```json\n" + validJson("generated-office-01", "default") + "\n```\n希望有帮助。");
        SceneGenerator g = gen(llm, 3, null);
        assertTrue(g.available());
        SceneGenerator.Result r = g.generate("一个 20×12 格的小办公室，5 个人，南北各一个出口");
        assertTrue(r.ok, String.valueOf(r.error));
        assertEquals(1, r.attempts);
        assertEquals("generated-office-01", r.scenarioId);
        assertEquals("generated-office-01.json", r.file);
        assertEquals(1, r.history.size());
        assertTrue(r.history.get(0).ok);
        assertNull(r.history.get(0).error);
        assertEquals(1, llm.requests.size());
        assertEquals("scenario", llm.requests.get(0).kind);
        assertEquals(-1, llm.requests.get(0).step);
        assertTrue(llm.requests.get(0).user.contains("小办公室"), "用户提示应包含原始需求");
        assertTrue(llm.requests.get(0).system.contains("ScenarioConfig"), "系统提示应说明目标格式");

        Path f = tmp.resolve("generated").resolve("generated-office-01.json");
        assertTrue(Files.exists(f));
        ScenarioConfig cfg = new ConfigLoader().load(f);
        assertEquals("generated-office-01", cfg.scenarioId);
        assertEquals(20, cfg.grid.nx);
        assertEquals(2, cfg.exits.size());
        assertEquals(5, cfg.agents.count);
        assertEquals(1, g.listGenerated().size());
        assertEquals("generated-office-01.json", g.listGenerated().get(0));
        // toJson 含页面需要的字段
        assertEquals("generated-office-01", r.toJson().path("scenarioId").asText());
        assertEquals(1, r.toJson().path("attempts").asInt());
    }

    @Test
    @DisplayName("第 1 轮缺必填字段 → 真实校验错误回喂 → 第 2 轮修正后通过（attempts=2，历史留两轮）")
    void repairsAfterValidationError() throws Exception {
        StubLlm llm = new StubLlm();
        // 第 1 轮：删掉 exits（exits 是必填顶层字段）
        String bad = validJson("generated-bad", "default").replaceFirst(
                "\"exits\":\\[.*?\\],\"simulation\"", "\"simulation\"");
        llm.queue.add(bad);
        llm.queue.add(validJson("generated-fixed", "default"));
        SceneGenerator g = gen(llm, 3, null);
        SceneGenerator.Result r = g.generate("一个小办公室");
        assertTrue(r.ok, String.valueOf(r.error));
        assertEquals(2, r.attempts);
        assertEquals("generated-fixed", r.scenarioId);
        assertEquals(2, r.history.size());
        assertFalse(r.history.get(0).ok);
        assertNotNull(r.history.get(0).error);
        assertTrue(r.history.get(0).error.contains("$.exits"), "真实校验错误（缺必填字段路径）应透出: " + r.history.get(0).error);
        assertTrue(r.history.get(1).ok);

        assertEquals(2, llm.requests.size());
        String secondUser = llm.requests.get(1).user;
        assertTrue(secondUser.contains("上一轮输出未通过校验"), "第 2 轮提示应说明是修正轮");
        assertTrue(secondUser.contains(r.history.get(0).error), "第 2 轮应回喂上一轮真实错误文本");
        assertTrue(secondUser.contains("generated-bad"), "第 2 轮应附带上一次输出供参考");
        // 失败轮不落盘
        assertFalse(Files.exists(tmp.resolve("generated").resolve("generated-bad.json")));
        assertTrue(Files.exists(tmp.resolve("generated").resolve("generated-fixed.json")));
    }

    @Test
    @DisplayName("模块注册表校验：未知模块被拒并回喂 → 第 2 轮改 default 后通过")
    void moduleValidatorFeedback() throws Exception {
        StubLlm llm = new StubLlm();
        llm.queue.add(validJson("generated-mod", "no-such-module"));
        llm.queue.add(validJson("generated-mod", "default"));
        final int[] calls = {0};
        SceneGenerator.ModuleValidator mv = new SceneGenerator.ModuleValidator() {
            @Override
            public String check(ScenarioConfig c) {
                calls[0]++;
                if (!"default".equals(c.agents.moduleId) && !"coordinated".equals(c.agents.moduleId)) {
                    return "MOD-001: 未注册的智能体模块: " + c.agents.moduleId;
                }
                return null;
            }
        };
        SceneGenerator g = gen(llm, 3, mv);
        SceneGenerator.Result r = g.generate("一个办公室");
        assertTrue(r.ok, String.valueOf(r.error));
        assertEquals(2, r.attempts);
        assertEquals(2, calls[0]);
        assertTrue(r.history.get(0).error.startsWith("MOD-001"), r.history.get(0).error);
        assertTrue(llm.requests.get(1).user.contains("MOD-001"));
        assertTrue(Files.exists(tmp.resolve("generated").resolve("generated-mod.json")));
    }

    @Test
    @DisplayName("3 轮都不过：ok=false、attempts=3、错误带最后原因、不落任何文件")
    void exhaustsRounds() throws Exception {
        StubLlm llm = new StubLlm();
        llm.queue.add(validJson("generated-x", "default").replace("\"schemaVersion\":\"1.0.0\"", "\"schemaVersion\":\"2.0.0\""));
        llm.queue.add(validJson("generated-x", "default").replace("\"schemaVersion\":\"1.0.0\"", "\"schemaVersion\":\"2.0.0\""));
        llm.queue.add("我不会输出 JSON");
        SceneGenerator g = gen(llm, 3, null);
        SceneGenerator.Result r = g.generate("一个办公室");
        assertFalse(r.ok);
        assertEquals(3, r.attempts);
        assertEquals(3, r.history.size());
        assertEquals(3, llm.requests.size());
        assertTrue(r.error.contains("共尝试 3 轮"), r.error);
        assertTrue(r.error.contains("JSON"), "最后错误应来自第 3 轮: " + r.error);
        assertFalse(r.toJson().has("file"));
        assertTrue(!Files.exists(tmp.resolve("generated")) || g.listGenerated().isEmpty(), "失败不应落盘");
    }

    @Test
    @DisplayName("模型调用异常：立即中止（不空转重试），错误码透传")
    void llmErrorAborts() throws Exception {
        StubLlm llm = new StubLlm();
        llm.queue.add(new LlmException("LLM-004", "timeout"));
        SceneGenerator g = gen(llm, 3, null);
        SceneGenerator.Result r = g.generate("一个办公室");
        assertFalse(r.ok);
        assertEquals(1, r.attempts);
        assertEquals(1, llm.requests.size());
        assertTrue(r.error.startsWith("LLM-004"), r.error);
        assertEquals(1, r.history.size());
        assertFalse(r.history.get(0).ok);
    }

    @Test
    @DisplayName("未配置 key / 空需求：直接拒绝，不发起任何调用")
    void unavailableAndBlankRequirement() throws Exception {
        StubLlm down = new StubLlm(false);
        SceneGenerator g1 = gen(down, 3, null);
        assertFalse(g1.available());
        SceneGenerator.Result r1 = g1.generate("一个办公室");
        assertFalse(r1.ok);
        assertTrue(r1.error.contains("MASON_LLM_API_KEY"), r1.error);
        assertTrue(down.requests.isEmpty());

        StubLlm up = new StubLlm();
        SceneGenerator g2 = gen(up, 3, null);
        SceneGenerator.Result r2 = g2.generate("   ");
        assertFalse(r2.ok);
        assertTrue(r2.error.contains("需求不能为空"), r2.error);
        assertTrue(up.requests.isEmpty());
    }

    @Test
    @DisplayName("extractJson：裸 JSON / 围栏包裹 / 前后废话 / 无 JSON")
    void extractJsonCases() {
        assertEquals("{\"a\":1}", SceneGenerator.extractJson("{\"a\":1}"));
        assertEquals("{\"a\":1}", SceneGenerator.extractJson("```json\n{\"a\":1}\n```"));
        assertEquals("{\"a\":{\"b\":2}}", SceneGenerator.extractJson("说明说明 {\"a\":{\"b\":2}} 结束"));
        assertNull(SceneGenerator.extractJson("没有花括号"));
        assertNull(SceneGenerator.extractJson(""));
        assertNull(SceneGenerator.extractJson(null));
    }

    @Test
    @DisplayName("safeId：非法字符归一并去掉路径穿越前缀")
    void safeIdCases() {
        assertEquals("generated-office-01", SceneGenerator.safeId("generated-office-01"));
        assertEquals("evil-id", SceneGenerator.safeId("../evil id"));
        assertEquals("a-b", SceneGenerator.safeId("a/b"));
        assertEquals("generated", SceneGenerator.safeId("  "));
        assertEquals("generated", SceneGenerator.safeId("中文场景"), "全非法字符回退为 generated");
        assertFalse(SceneGenerator.safeId("../../etc/passwd").contains("/"), "不得保留路径分隔符");
    }
}