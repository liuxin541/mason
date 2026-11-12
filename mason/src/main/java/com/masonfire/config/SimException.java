package com.masonfire.config;

/**
 * 仿真运行期异常，携带 PRD-PROD v2.6 错误码（SIM-002 / MOD-003 等）。
 *
 * <p>由 {@code AgentModule} 抛出，仿真内核须隔离（SIM-002），不导致内核崩溃。
 */
public class SimException extends Exception {

    private static final long serialVersionUID = 1L;

    private final String code;

    public SimException(String code, String message) {
        super(message);
        this.code = code;
    }

    public SimException(String code, String message, Throwable cause) {
        super(message, cause);
        this.code = code;
    }

    public String code() {
        return code;
    }
}
