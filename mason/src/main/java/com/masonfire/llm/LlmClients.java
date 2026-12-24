package com.masonfire.llm;

import java.io.IOException;
import java.nio.file.Path;

/**
 * LLM 客户端装配（V1.3）：把「环境变量 → 客户端」的选择集中在一处，调用方只拿到 {@link LlmClient}。
 */
public final class LlmClients {

    private LlmClients() {
    }

    /** 永远不可用的客户端：未配置 key 时的降级实现（{@code available()==false}）。 */
    public static LlmClient unavailable() {
        return UNAVAILABLE;
    }

    private static final LlmClient UNAVAILABLE = new LlmClient() {
        @Override
        public boolean available() {
            return false;
        }

        @Override
        public LlmReply complete(LlmRequest req) throws LlmException {
            throw new LlmException("LLM-001", "LLM 未配置或已关闭（在 config/llm.properties 写 apiKey，或设置 " + LlmConfig.ENV_API_KEY + "）");
        }

        @Override
        public String describe() {
            return "unavailable";
        }
    };

    /**
     * 在线模式：按环境变量构造 HTTP 客户端；若提供 {@code recordFile} 则包一层录制器。
     * 未配置 key 时返回 {@link #unavailable()}，不抛异常。
     */
    public static LlmClient fromEnv(Path recordFile) {
        LlmConfig cfg = LlmConfig.fromEnv();
        if (!cfg.enabled()) {
            return unavailable();
        }
        return withRecording(new HttpLlmClient(cfg), recordFile);
    }

    /**
     * 场景生成专用（V1.3 M5）：沿用环境变量，但把单次超时抬到不低于 {@code minTimeoutMs}。
     *
     * <p>为什么要单独一档：分析与指挥的输出通常几百 token（默认 15s 足够），而生成整份场景 JSON
     * 的输出明显更长、更慢，同一个超时会让生成稳定撞 LLM-004；其余配置（key/base/model/预算）不变。
     */
    public static LlmClient fromEnvForGeneration(Path recordFile, int minTimeoutMs) {
        LlmConfig cfg = LlmConfig.fromEnv();
        if (!cfg.enabled()) {
            return unavailable();
        }
        int timeout = Math.max(cfg.timeoutMs, minTimeoutMs);
        return withRecording(new HttpLlmClient(
                new LlmConfig(cfg.apiKey, cfg.baseUrl, cfg.model, timeout, cfg.maxCalls)), recordFile);
    }

    /** 给定配置构造（测试/嵌入用）：未启用时返回 unavailable。 */
    public static LlmClient fromConfig(LlmConfig cfg, Path recordFile) {
        if (!cfg.enabled()) {
            return unavailable();
        }
        return withRecording(new HttpLlmClient(cfg), recordFile);
    }

    /** 回放模式：读录制文件；文件不存在时返回空回放（可用，但任何调用都会 LLM-005）。 */
    public static LlmClient replay(Path recordFile) throws IOException {
        return ReplayLlmClient.load(recordFile);
    }

    private static LlmClient withRecording(LlmClient base, Path recordFile) {
        if (recordFile == null) {
            return base;
        }
        return new RecordingLlmClient(base, new LlmCallRecorder(recordFile));
    }
}