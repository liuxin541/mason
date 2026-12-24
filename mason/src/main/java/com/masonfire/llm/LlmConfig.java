package com.masonfire.llm;

import java.util.Map;

/**
 * LLM 接入配置（V1.3）：全部来自环境变量，**不入库、不进 manifest**。
 *
 * <table border="1">
 *   <caption>环境变量</caption>
 *   <tr><th>变量</th><th>默认</th><th>含义</th></tr>
 *   <tr><td>{@code MASON_LLM_API_KEY}</td><td>（空）</td><td>API key；为空或 {@code off} 时整个 LLM 层关闭</td></tr>
 *   <tr><td>{@code MASON_LLM_BASE_URL}</td><td>{@code https://api.siliconflow.cn/v1}</td><td>OpenAI 兼容 base（拼 {@code /chat/completions}）</td></tr>
 *   <tr><td>{@code MASON_LLM_MODEL}</td><td>{@code Qwen/Qwen2.5-7B-Instruct}</td><td>模型 id（默认选非思考型小模型：低时延、JSON 稳定）</td></tr>
 *   <tr><td>{@code MASON_LLM_TIMEOUT_MS}</td><td>{@code 15000}</td><td>单次调用超时</td></tr>
 *   <tr><td>{@code MASON_LLM_MAX_CALLS}</td><td>{@code 200}</td><td>单进程（单 run）调用总预算，超出后调用方应停止发起</td></tr>
 * </table>
 */
public final class LlmConfig {

    public static final String ENV_API_KEY = "MASON_LLM_API_KEY";
    public static final String ENV_BASE_URL = "MASON_LLM_BASE_URL";
    public static final String ENV_MODEL = "MASON_LLM_MODEL";
    public static final String ENV_TIMEOUT_MS = "MASON_LLM_TIMEOUT_MS";
    public static final String ENV_MAX_CALLS = "MASON_LLM_MAX_CALLS";

    public static final String DEFAULT_BASE_URL = "https://api.siliconflow.cn/v1";
    public static final String DEFAULT_MODEL = "Qwen/Qwen2.5-7B-Instruct";
    public static final int DEFAULT_TIMEOUT_MS = 15000;
    public static final int DEFAULT_MAX_CALLS = 200;

    public final String apiKey;
    public final String baseUrl;
    public final String model;
    public final int timeoutMs;
    public final int maxCalls;

    public LlmConfig(String apiKey, String baseUrl, String model, int timeoutMs, int maxCalls) {
        this.apiKey = apiKey == null ? "" : apiKey.trim();
        this.baseUrl = trimTrailingSlash(baseUrl == null || baseUrl.trim().isEmpty() ? DEFAULT_BASE_URL : baseUrl.trim());
        this.model = (model == null || model.trim().isEmpty()) ? DEFAULT_MODEL : model.trim();
        this.timeoutMs = timeoutMs > 0 ? timeoutMs : DEFAULT_TIMEOUT_MS;
        this.maxCalls = maxCalls > 0 ? maxCalls : DEFAULT_MAX_CALLS;
    }

    public static LlmConfig fromEnv() {
        return from(System.getenv());
    }

    public static LlmConfig from(Map<String, String> env) {
        String key = env.get(ENV_API_KEY);
        String baseUrl = env.get(ENV_BASE_URL);
        String model = env.get(ENV_MODEL);
        int timeout = parseInt(env.get(ENV_TIMEOUT_MS), DEFAULT_TIMEOUT_MS);
        int maxCalls = parseInt(env.get(ENV_MAX_CALLS), DEFAULT_MAX_CALLS);
        return new LlmConfig(key, baseUrl, model, timeout, maxCalls);
    }

    /** 是否启用：key 非空且不是 {@code off}。 */
    public boolean enabled() {
        return !apiKey.isEmpty() && !"off".equalsIgnoreCase(apiKey);
    }

    public String endpoint() {
        return baseUrl + "/chat/completions";
    }

    /** 面板/日志用：只暴露 key 是否已配置，不暴露内容。 */
    public String describe() {
        return "model=" + model + " base=" + baseUrl + " timeoutMs=" + timeoutMs
                + " maxCalls=" + maxCalls + " key=" + (enabled() ? "set" : "unset");
    }

    private static String trimTrailingSlash(String s) {
        int end = s.length();
        while (end > 0 && s.charAt(end - 1) == '/') {
            end--;
        }
        return s.substring(0, end);
    }

    private static int parseInt(String s, int def) {
        if (s == null || s.trim().isEmpty()) {
            return def;
        }
        try {
            return Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }
}