package com.masonfire.config;

/**
 * 配置/启动阶段异常，携带 PRD-PROD v2.6 §7.5 错误码与字段路径。
 *
 * <p>M1 覆盖：CFG-001（Schema/字段）、CFG-002（文件不可读）、CFG-003（主版本不兼容）、
 * CFG-008（阈值/参数非法）、CFG-010~CFG-013 由后续配置校验阶段扩展。
 */
public class ConfigException extends Exception {

    private static final long serialVersionUID = 1L;

    private final String code;
    private final String path;

    public ConfigException(String code, String path, String message) {
        super(message);
        this.code = code;
        this.path = path;
    }

    public ConfigException(String code, String message) {
        this(code, null, message);
    }

    public String code() {
        return code;
    }

    public String path() {
        return path;
    }

    /** 日志/CLI 输出格式：{@code [CODE] path: message}。 */
    public String render() {
        StringBuilder sb = new StringBuilder("[").append(code).append("] ");
        if (path != null && path.length() > 0) {
            sb.append(path).append(": ");
        }
        return sb.append(getMessage()).toString();
    }
}
