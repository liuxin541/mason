package com.masonfire.llm.command;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.masonfire.core.HoldSpec;
import com.masonfire.core.SimContext;
import com.masonfire.llm.advice.Advice;
import com.masonfire.util.TextFiles;

import java.nio.charset.StandardCharsets;
import java.nio.file.StandardOpenOption;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * V1.3 M4：指挥动作的落地实现（无头实验与 CommanderService 共用）。
 *
 * <p>为什么需要它：{@code SimHttpServer.SimController} 的 applyGuidance / applyHold / applyBlockExit 是
 * 人工点击的收口，但三臂对照实验是**无头**跑的（不经 HTTP），必须有一份与 controller 语义一致的
 * 通用执行器——否则「实验里 LLM 指挥员」与「网页上人工点」就会出现两套动作语义，对照结论不可信。
 *
 * <p>语义逐条对齐 controller：
 * <ul>
 *   <li>guidance：exitId 须在 {@code grid.exitIds()} 内；clear/空 → 撤销；exitId2 合法且 ≠ 主出口；
 *       quota ∈ [0,1]（默认 1.0）；写 guidanceExit/Exit2/Quota/Step，guidanceVersion++；</li>
 *   <li>hold：经 {@link HoldSpec#parse} 做同一套边界校验；steps=0 表示撤销；orderHoldVersion++；</li>
 *   <li>blockExit：清掉该出口所有 cell 的出口标记；若被堵的正是当前指引出口则清除指引；
 *       置 {@code pendingExitChange=true} 交内核下一帧统一收口（exitSetVersion+1 / agent_reroute）；</li>
 *   <li>干预记录追加到 {@code <runDir>/interventions.jsonl}，字段与 controller 一致，额外带
 *       {@code actor}（manual / heuristic / llm）用于区分决定者。</li>
 * </ul>
 *
 * @return {@code null} 表示成功，否则返回错误码字符串（CFG-001 / SIM-002）
 */
public final class InterventionOps {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private InterventionOps() {
    }

    public static String apply(SimContext ctx, Advice.Suggestion s, String actor) {
        if (s == null) {
            return "CFG-001: 空动作";
        }
        return apply(ctx, s.action, s.params, actor);
    }

    public static String apply(SimContext ctx, String action, Map<String, String> params, String actor) {
        if (ctx == null) {
            return "SIM-002: 仿真未加载";
        }
        if (action == null || action.isEmpty()) {
            return "CFG-001: 缺少 action";
        }
        Map<String, String> p = params == null ? Collections.<String, String>emptyMap() : params;
        switch (action) {
            case "guidance":
                return applyGuidance(ctx, p.get("exitId"), p.get("exitId2"), p.get("quota"), actor);
            case "clearGuidance":
                return applyGuidance(ctx, null, null, null, actor);
            case "hold":
                return applyHold(ctx, p.get("steps"), p.get("scope"), p.get("period"), p.get("stagger"), actor);
            case "clearHold":
                return applyHold(ctx, "0", "all", null, null, actor);
            case "blockExit":
                return applyBlockExit(ctx, p.get("exitId"), actor);
            default:
                return "CFG-001: 未知动作 " + action;
        }
    }

    public static String applyGuidance(SimContext ctx, String exitId, String exitId2, String quotaRaw, String actor) {
        boolean clear = exitId == null || exitId.isEmpty() || "clear".equalsIgnoreCase(exitId);
        List<String> ids = ctx.grid.exitIds();
        int idx = -1;
        if (!clear) {
            idx = ids.indexOf(exitId);
            if (idx < 0) {
                return "CFG-001: 未知出口 " + exitId + "（可用: " + String.join(",", ids) + "）";
            }
        }
        int idx2 = -1;
        double quota = 1.0;
        if (!clear && exitId2 != null && !exitId2.isEmpty()) {
            idx2 = ids.indexOf(exitId2);
            if (idx2 < 0) {
                return "CFG-001: 未知分流出口 " + exitId2 + "（可用: " + String.join(",", ids) + "）";
            }
            if (idx2 == idx) {
                return "CFG-001: 分流出口不能与主出口相同";
            }
            if (quotaRaw != null && !quotaRaw.isEmpty()) {
                try {
                    quota = Double.parseDouble(quotaRaw.trim());
                } catch (NumberFormatException e) {
                    return "CFG-001: quota 必须是 0..1 的小数";
                }
                if (quota < 0.0 || quota > 1.0) {
                    return "CFG-001: quota 必须在 0..1";
                }
            }
        }
        ctx.guidanceExit = idx;
        ctx.guidanceExit2 = idx2;
        ctx.guidanceQuota = quota;
        ctx.guidanceStep = ctx.step;
        ctx.guidanceVersion++;
        append(ctx, clear ? "guidance_clear" : (idx2 >= 0 ? "guidance_split" : "guidance_set"), exitId, idx, actor);
        return null;
    }

    public static String applyHold(SimContext ctx, String stepsRaw, String scopeRaw, String periodRaw,
                                   String staggerRaw, String actor) {
        HoldSpec spec;
        try {
            spec = HoldSpec.parse(stepsRaw, scopeRaw, periodRaw, staggerRaw);
        } catch (HoldSpec.Invalid e) {
            return e.getMessage();
        }
        ctx.orderHoldSteps = spec.steps;
        ctx.orderHoldScope = spec.scope;
        ctx.orderHoldPeriod = spec.period;
        ctx.orderHoldStagger = spec.stagger;
        ctx.orderHoldStep = ctx.step;
        ctx.orderHoldVersion++;
        append(ctx, spec.logType(), spec.logDetail(), -1, actor);
        return null;
    }

    public static String applyBlockExit(SimContext ctx, String exitId, String actor) {
        if (exitId == null || exitId.isEmpty()) {
            return "CFG-001: 缺少 exitId";
        }
        List<String> ids = ctx.grid.exitIds();
        int idx = ids.indexOf(exitId);
        if (idx < 0) {
            return "CFG-001: 未知出口 " + exitId + "（可用: " + String.join(",", ids) + "）";
        }
        int closed = 0;
        for (int i = 0; i < ctx.grid.size(); i++) {
            if (ctx.grid.exitIndexAt(i) == idx && ctx.grid.clearExitAt(i)) {
                closed++;
            }
        }
        if (closed == 0) {
            return "SIM-002: 出口 " + exitId + " 已封闭";
        }
        if (ctx.guidanceExit == idx) {
            ctx.guidanceExit = -1;
            ctx.guidanceVersion++;
        }
        ctx.pendingExitChange = true;
        append(ctx, "exit_block", exitId, idx, actor);
        return null;
    }

    /** 追加一条干预记录（JSON Lines）；写失败不影响仿真。字段与 controller 的 appendIntervention 同构 + actor。 */
    private static void append(SimContext ctx, String type, String detail, int exitIndex, String actor) {
        if (ctx.runDir == null) {
            return;
        }
        try {
            ObjectNode o = MAPPER.createObjectNode();
            o.put("step", ctx.step);
            o.put("time", Math.round(ctx.time * 1000.0) / 1000.0);
            o.put("type", type);
            if (detail != null && !detail.isEmpty()) {
                o.put("exitId", detail);
            }
            o.put("exitIndex", exitIndex);
            o.put("module", ctx.agentModule == null ? "" : ctx.agentModule.id());
            o.put("applied", ctx.agentModule != null && ctx.agentModule.consumesGuidance());
            if (actor != null && !actor.isEmpty()) {
                o.put("actor", actor);
            }
            TextFiles.write(ctx.runDir.resolve("interventions.jsonl"),
                    MAPPER.writeValueAsString(o) + System.lineSeparator(),
                    StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (Exception ignored) {
            // 干预日志是旁路证据，写不进去也不影响跑数
        }
    }
}