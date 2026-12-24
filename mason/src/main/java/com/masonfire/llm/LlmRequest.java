package com.masonfire.llm;

/**
 * 一次 LLM 调用的请求（V1.3 LLM 能力层）。
 *
 * <p>{@code kind} 与 {@code step} 是**元数据**而非提示词内容：录制与回放按
 * {@code kind|step|requestHash} 对齐（例如 {@code advice}/第 42 步），使回放能逐位还原
 * 当时的调用，而不依赖模型重算。
 */
public final class LlmRequest {

    /** 调用类别：{@code advice}（实时分析师）/ {@code commander}（指挥员）/ {@code scenario}（场景生成）。 */
    public final String kind;
    /** 触发时的仿真步号；与仿真无关的调用（如场景生成）填 -1。 */
    public final int step;
    public final String system;
    public final String user;
    public final double temperature;
    public final int maxTokens;

    public LlmRequest(String kind, int step, String system, String user, double temperature, int maxTokens) {
        this.kind = kind == null ? "generic" : kind;
        this.step = step;
        this.system = system == null ? "" : system;
        this.user = user == null ? "" : user;
        this.temperature = temperature;
        this.maxTokens = maxTokens;
    }

    /** 默认采样：温度 0.2、上限 1024 token（分析/指挥类输出通常远短于此）。 */
    public static LlmRequest of(String kind, int step, String system, String user) {
        return new LlmRequest(kind, step, system, user, 0.2, 1024);
    }

    public LlmRequest withSampling(double temperature, int maxTokens) {
        return new LlmRequest(kind, step, system, user, temperature, maxTokens);
    }

    /** 请求指纹：系统提示 + 用户提示的 SHA-256（十六进制）。 */
    public String fingerprint() {
        return com.masonfire.config.ConfigHasher.sha256(system + "\n--\n" + user);
    }
}