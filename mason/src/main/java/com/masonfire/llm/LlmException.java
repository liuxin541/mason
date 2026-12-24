package com.masonfire.llm;

/**
 * LLM 调用失败（V1.3）。错误码：
 * <ul>
 *   <li>{@code LLM-001} 未配置 / 已禁用（无 key 或显式关闭）</li>
 *   <li>{@code LLM-002} HTTP 层失败（非 2xx、网络错误）</li>
 *   <li>{@code LLM-003} 响应解析失败（无 choices / 无 content）</li>
 *   <li>{@code LLM-004} 超时 / 被中断</li>
 *   <li>{@code LLM-005} 回放缺失（录制文件中找不到对应调用）</li>
 * </ul>
 *
 * <p>消息中**永不包含** API key；HTTP 错误体截断到 300 字符。
 */
public class LlmException extends Exception {

    private final String code;

    public LlmException(String code, String message) {
        super(message);
        this.code = code;
    }

    public LlmException(String code, String message, Throwable cause) {
        super(message, cause);
        this.code = code;
    }

    public String code() {
        return code;
    }
}