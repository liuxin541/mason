package com.masonfire.output;

/** §7.5 OUT-001（输出 Schema 校验失败）/ OUT-002（写盘失败）。 */
public class OutputException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final String code;

    public OutputException(String code, String message) {
        super(code + " " + message);
        this.code = code;
    }

    public OutputException(String code, String message, Throwable cause) {
        super(code + " " + message, cause);
        this.code = code;
    }

    public String code() {
        return code;
    }
}
