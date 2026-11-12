package com.masonfire.facility;

/**
 * 插件异常（docs/spec/facility-plugin.md §1）。
 *
 * <p>插件<b>只</b>通过本异常上报错误，不抛 {@code Throwable}；隔离层 catch 后记录并跳过该插件，
 * 不中断仿真。
 */
public class PluginException extends Exception {

    private final String errorCode;

    public PluginException(String errorCode, String message) {
        super(message);
        this.errorCode = errorCode;
    }

    public PluginException(String errorCode, String message, Throwable cause) {
        super(message, cause);
        this.errorCode = errorCode;
    }

    public String getErrorCode() {
        return errorCode;
    }
}
