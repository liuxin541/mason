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
            throw new LlmException("LLM-001", "LLM 未配置或已关闭（" + LlmConfig.ENV_API_KEY + " 未设置）");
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