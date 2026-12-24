package com.masonfire.llm;

/**
 * LLM 客户端契约（V1.3）。实现：
 * <ul>
 *   <li>{@link HttpLlmClient} —— 真实调用（OpenAI 兼容 {@code /chat/completions}）</li>
 *   <li>{@link RecordingLlmClient} —— 装饰器：把每次调用写入 jsonl，供回放/审计</li>
 *   <li>{@link ReplayLlmClient} —— 只读录制文件重放，不联网、逐位还原</li>
 * </ul>
 *
 * <p>约定：{@link #complete(LlmRequest)} 不重试（重试策略由调用方按业务决定）；
 * 失败抛 {@link LlmException}，消息不含 API key。
 */
public interface LlmClient {

    /** 是否可用（已配置 key 且未被关闭）。不可用时调用方应整体降级为 no-op，而不是反复尝试。 */
    boolean available();

    LlmReply complete(LlmRequest req) throws LlmException;

    /** 供日志/面板展示的客户端描述（不含任何密钥）。 */
    default String describe() {
        return getClass().getSimpleName();
    }
}