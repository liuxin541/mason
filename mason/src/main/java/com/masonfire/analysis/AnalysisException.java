package com.masonfire.analysis;

/** 分析与对比报告异常：携带错误码（CMP-xxx），与 §7.5 错误码风格一致。 */
public class AnalysisException extends Exception {

    private final String code;

    public AnalysisException(String code, String message) {
        super(message);
        this.code = code;
    }

    public String getCode() {
        return code;
    }

    /** 渲染为 {@code CODE: message}，与 ConfigException#render 一致。 */
    public String render() {
        return code + ": " + getMessage();
    }
}
