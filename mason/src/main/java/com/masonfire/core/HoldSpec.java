package com.masonfire.core;

/**
 * 停令参数的解析与校验（{@code /hold} 的语义，FR-25 / AC-25-01~04）。
 *
 * <p>从 HTTP 层抽出来的唯一原因是要能单测：四个参数互相约束（{@code steps ≤ period}、
 * {@code stagger} 只在占空比模式下有效），这些边界以前只写在 handler 里，测不到。
 *
 * <p>错误串与 {@code SimHttpServer.applyHold} 原先返回的完全一致（含错误码前缀），
 * 调用方直接把 {@link Invalid#getMessage()} 回给前端即可。
 */
public final class HoldSpec {

    public static final int MAX = 200;
    public static final String SCOPE_SET = "all|odd|even|smoky|clean|queue|flow";

    /** 停几步；0 表示解除。 */
    public final int steps;
    /** 0=all 1=odd 2=even 3=smoky 4=clean 5=queue 6=flow。 */
    public final int scope;
    /** 规范化后的 scope 名，用于干预日志与响应回显。 */
    public final String scopeName;
    /** 占空比周期；0 = 一次性停令。 */
    public final int period;
    /** 错相：0=同相，1=按序号铺开（仅 period>0）。 */
    public final int stagger;

    private HoldSpec(int steps, int scope, String scopeName, int period, int stagger) {
        this.steps = steps;
        this.scope = scope;
        this.scopeName = scopeName;
        this.period = period;
        this.stagger = stagger;
    }

    /** 解除停令。 */
    public boolean cleared() {
        return steps == 0;
    }

    /** 占空比模式。 */
    public boolean duty() {
        return period > 0;
    }

    /** 干预日志的 type。 */
    public String logType() {
        if (steps == 0) {
            return "hold_clear";
        }
        return period > 0 ? "hold_duty" : "hold_order";
    }

    /** 干预日志的 exitId 位（停令没有出口，这里放参数摘要）。 */
    public String logDetail() {
        if (period <= 0) {
            return scopeName + ":" + steps;
        }
        return scopeName + ":" + steps + "/" + period + (stagger > 0 ? "@stagger" : "");
    }

    public static HoldSpec parse(String stepsRaw, String scopeRaw, String periodRaw, String staggerRaw)
            throws Invalid {
        int steps;
        try {
            steps = Integer.parseInt(stepsRaw == null ? "" : stepsRaw.trim());
        } catch (NumberFormatException e) {
            throw new Invalid("CFG-001: steps 必须是整数");
        }
        if (steps < 0 || steps > MAX) {
            throw new Invalid("CFG-001: steps 必须在 0.." + MAX);
        }
        int period = 0;
        if (periodRaw != null && !periodRaw.trim().isEmpty()) {
            try {
                period = Integer.parseInt(periodRaw.trim());
            } catch (NumberFormatException e) {
                throw new Invalid("CFG-001: period 必须是整数");
            }
            if (period < 0 || period > MAX) {
                throw new Invalid("CFG-001: period 必须在 0.." + MAX);
            }
            if (period > 0 && steps > period) {
                throw new Invalid("CFG-001: steps 不能大于 period");
            }
        }
        String scope = scopeRaw == null ? "all" : scopeRaw.trim().toLowerCase(java.util.Locale.ROOT);
        int scopeCode;
        if ("all".equals(scope) || scope.isEmpty()) {
            scopeCode = 0;
            scope = "all";
        } else if ("odd".equals(scope)) {
            scopeCode = 1;
        } else if ("even".equals(scope)) {
            scopeCode = 2;
        } else if ("smoky".equals(scope)) {
            scopeCode = 3;
        } else if ("clean".equals(scope)) {
            scopeCode = 4;
        } else if ("queue".equals(scope)) {
            scopeCode = 5;
        } else if ("flow".equals(scope)) {
            scopeCode = 6;
        } else {
            throw new Invalid("CFG-001: scope 必须是 " + SCOPE_SET);
        }
        int stagger = 0;
        if (staggerRaw != null && !staggerRaw.trim().isEmpty()) {
            try {
                stagger = Integer.parseInt(staggerRaw.trim());
            } catch (NumberFormatException e) {
                throw new Invalid("CFG-001: stagger 必须是 0 或 1");
            }
            if (stagger != 0 && stagger != 1) {
                throw new Invalid("CFG-001: stagger 必须是 0 或 1");
            }
            if (period == 0) {
                throw new Invalid("CFG-001: stagger 只用于占空比（period>0）");
            }
        }
        return new HoldSpec(steps, scopeCode, scope, period, stagger);
    }

    /** 参数非法；message 即前端可读的错误串（带 CFG-001 前缀）。 */
    public static final class Invalid extends Exception {
        Invalid(String message) {
            super(message);
        }
    }
}
