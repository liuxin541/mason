package com.masonfire.bim;

/**
 * BIM / IFC 解析异常，携带 PRD-PROD v2.7 错误码。
 *
 * <p>阶段 B 计划：BIM-001（空文件 / SPF 结构损坏）、BIM-002（单位缺失或几何异常）、
 * BIM-003（几何超出 gridMax 硬上限）。B1 骨架阶段只抛出 BIM-001；
 * B2/B3 在白名单映射与 2D 提取时补齐 BIM-002/003。
 */
public class BimException extends Exception {

    private static final long serialVersionUID = 1L;

    private final String code;

    public BimException(String code, String message) {
        super(message);
        this.code = code;
    }

    public BimException(String code, String message, Throwable cause) {
        super(message, cause);
        this.code = code;
    }

    public String code() {
        return code;
    }

    /** 日志/CLI 输出格式：{@code [CODE] message}。 */
    public String render() {
        return "[" + code + "] " + getMessage();
    }
}
