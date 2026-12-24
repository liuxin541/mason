package com.masonfire.llm;

/** 一次 LLM 调用的成功结果（模型返回的文本 + 计量信息）。 */
public final class LlmReply {

    public final String content;
    public final String model;
    public final long latencyMs;
    public final int promptTokens;
    public final int completionTokens;

    public LlmReply(String content, String model, long latencyMs, int promptTokens, int completionTokens) {
        this.content = content == null ? "" : content;
        this.model = model == null ? "" : model;
        this.latencyMs = latencyMs;
        this.promptTokens = promptTokens;
        this.completionTokens = completionTokens;
    }
}