package com.masonfire.llm;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 真实联调测试（默认跳过）：仅在设置 {@code MASON_LLM_LIVE=1} 且配置了
 * {@code MASON_LLM_API_KEY} 时执行。**不进入常规 CI**，避免测试依赖外网与密钥。
 *
 * <p>运行：{@code $env:MASON_LLM_LIVE='1'; mvn -o -pl mason test -Dtest=LlmLiveIT}
 */
@EnabledIfEnvironmentVariable(named = "MASON_LLM_LIVE", matches = "1")
class LlmLiveIT {

    @Test
    @DisplayName("真实调用一次：返回非空内容，耗时可观测")
    void liveCall() throws Exception {
        LlmConfig cfg = LlmConfig.fromEnv();
        assertTrue(cfg.enabled(), "需要设置 " + LlmConfig.ENV_API_KEY);
        HttpLlmClient client = new HttpLlmClient(cfg);
        LlmReply reply = client.complete(LlmRequest.of("smoke", -1,
                "你是测试助手，只输出 JSON。", "请只输出 {\"ok\":true}").withSampling(0.0, 32));
        System.out.println("[LlmLiveIT] model=" + reply.model + " latencyMs=" + reply.latencyMs
                + " promptTokens=" + reply.promptTokens + " completionTokens=" + reply.completionTokens
                + " content=" + reply.content);
        assertFalse(reply.content.trim().isEmpty());
    }
}