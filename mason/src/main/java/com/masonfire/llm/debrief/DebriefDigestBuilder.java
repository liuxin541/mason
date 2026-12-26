package com.masonfire.llm.debrief;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 仿真复盘（V3-15）的摘要构造器：把「当前运行的 StateDigest + output.json metrics + interventions.jsonl
 * + commander 状态」压成一份紧凑、只含事实的 JSON，交给 LLM 生成只读复盘。
 *
 * <p>不拷贝 output.json 里逐 agent 的大 map（reroute_count/smoke_exposure/congestion_density 等），
 * 只做聚合与标量筛选；所有数字原样保留，不改口径、不估算。
 */
public final class DebriefDigestBuilder {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int MAX_RECENT_INTERVENTIONS = 8;
    private static final int MAX_EVENTS = 8;
    private static final int MAX_EXITS = 8;

    private DebriefDigestBuilder() {
    }

    /**
     * @param runInfo          运行元数据（scenarioId/finalized/terminated/step/time/terminationReason/moduleId 等）
     * @param digestJson       最新 StateDigest JSON；尚未采样时可为 null
     * @param outputRoot       output.json 根节点（含 metrics）；尚未收尾时可为 null
     * @param commander        CommanderService.statusJson()（可空）
     * @param interventionLines interventions.jsonl 的原始行（可空）
     */
    public static ObjectNode build(JsonNode runInfo, JsonNode digestJson, JsonNode outputRoot,
                                   JsonNode commander, List<String> interventionLines) {
        ObjectNode out = MAPPER.createObjectNode();
        out.set("run", runInfo != null && runInfo.isObject() ? runInfo.deepCopy() : MAPPER.createObjectNode());
        ArrayNode facts = out.putArray("keyFacts");

        ObjectNode notes = out.putObject("fieldNotes");
        notes.put("population", "来自最新一次 StateDigest 采样；若运行仍在进行，可能不是终态");
        notes.put("finalMetrics", "来自本次 runDir/output.json 的 metrics；仅当存在时可用，缺失时不要编造最终指标");
        notes.put("interventions", "来自 runDir/interventions.jsonl 聚合（人工/规则/LLM 干预记录）");
        notes.put("commander", "来自 CommanderService 状态快照（mode=off|heuristic|llm）");
        notes.put("recentFlowPerSec", "exits[].recentFlowPerSec 是采样窗口内通过人数/窗口秒数；仿真终止或停止后通常为 0，不能据此判定全程流量低；exits[].evacuated 才是全程累计撤离人数");

        // ---- 局面摘要（最新采样） ----
        if (digestJson != null && digestJson.isObject()) {
            copyIfPresent(digestJson, out, "population", "smokeExposure");
            JsonNode pop = digestJson.path("population");
            ObjectNode popOut = out.path("population").isObject() ? (ObjectNode) out.path("population") : null;
            if (popOut != null && pop.isObject() && pop.has("total")) {
                int total = pop.path("total").asInt();
                int ev = pop.path("evacuated").asInt();
                facts.add("当前局面（最新采样）：总 " + total + " 人，在场 " + pop.path("active").asInt()
                        + "，已撤离 " + ev + "，失能 " + pop.path("incapacitated").asInt()
                        + "，停滞 " + pop.path("stuck").asInt()
                        + "，累计改道 " + pop.path("totalReroutes").asInt());
                ObjectNode derived = out.putObject("derived");
                derived.put("evacuatedRatePct", total > 0 ? Math.round(ev * 1000.0 / total) / 10.0 : 0.0);
                derived.put("allEvacuated", total > 0 && ev >= total);
                derived.put("hasIncapacitated", pop.path("incapacitated").asInt() > 0);
                derived.put("hasActive", pop.path("active").asInt() > 0);
                if (ev < total) {
                    facts.add("未全撤：总 " + total + " 人中已撤离 " + ev + "、失能 " + pop.path("incapacitated").asInt()
                            + "、在场 " + pop.path("active").asInt() + "（撤离率 "
                            + derived.path("evacuatedRatePct").asDouble() + "%）；在场=0 仅表示无仍可行动人员，不代表已全部撤离，失能人员不得描述为已撤离");
                }
            }
            JsonNode cg = digestJson.path("congestion");
            if (cg.isObject()) {
                ObjectNode c = out.putObject("congestion");
                copyIfPresent(cg, c, "maxCellOccupancy", "crowdedCells");
                if (cg.path("hotCells").isArray()) c.put("hotCellsCount", cg.path("hotCells").size());
            }
            JsonNode exits = digestJson.path("exits");
            if (exits.isArray() && exits.size() > 0) {
                ArrayNode arr = out.putArray("exits");
                List<String> exitBits = new ArrayList<>();
                int n = 0;
                for (JsonNode e : exits) {
                    if (n++ >= MAX_EXITS) break;
                    ObjectNode en = arr.addObject();
                    copyIfPresent(e, en, "id", "width", "assignedActive", "evacuated", "recentFlowPerSec");
                    exitBits.add(e.path("id").asText("?") + "=" + e.path("evacuated").asInt()
                            + "（在场指派 " + e.path("assignedActive").asInt() + "）");
                }
                if (!exitBits.isEmpty()) facts.add("各出口累计撤离/在场指派：" + String.join("，", exitBits));
            }
            JsonNode evs = digestJson.path("events");
            if (evs.isArray() && evs.size() > 0) {
                ArrayNode recent = out.putArray("recentEvents");
                int start = Math.max(0, evs.size() - MAX_EVENTS);
                for (int i = start; i < evs.size(); i++) recent.add(evs.get(i).deepCopy());
            }
        } else {
            out.putNull("population");
            out.putNull("exits");
            out.putObject("derived").put("sampled", false);
            facts.add("尚无局面采样摘要（仿真可能尚未步进）；不要编造人口与出口数字");
        }

        // ---- output.json 指标（收尾后才有） ----
        JsonNode metrics = outputRoot != null && outputRoot.isObject() ? outputRoot.path("metrics") : null;
        if (metrics != null && metrics.isObject() && !metrics.isEmpty()) {
            ObjectNode fm = out.putObject("finalMetrics");
            copyIfPresent(metrics, fm, "evac_completion_time", "incapacitated_count", "stuck_agent_count",
                    "avg_waiting_steps", "incomplete", "exit_flow");
            JsonNode rr = metrics.path("reroute_count");
            if (rr.isObject()) {
                int rt = 0;
                Iterator<JsonNode> it = rr.elements();
                while (it.hasNext()) rt += it.next().asInt(0);
                fm.put("rerouteTotal", rt);
            }
            JsonNode se = metrics.path("smoke_exposure");
            if (se.isObject()) {
                double sum = 0;
                double max = 0;
                int cnt = 0;
                Iterator<JsonNode> it = se.elements();
                while (it.hasNext()) {
                    double v = it.next().asDouble(0);
                    sum += v;
                    if (v > max) max = v;
                    cnt++;
                }
                if (cnt > 0) {
                    fm.put("smokeExposureMax", Math.round(max * 100.0) / 100.0);
                    fm.put("smokeExposureMean", Math.round((sum / cnt) * 100.0) / 100.0);
                }
            }
            // 聚合后的指标已足够复盘；不把逐 agent 大 map / 拥堵坐标表塞进提示词
            JsonNode dv = out.get("derived");
            if (dv instanceof ObjectNode && dv.has("allEvacuated")) {
                ((ObjectNode) dv).put("hasFinalMetrics", true);
            }
            String evac = metrics.path("evac_completion_time").isNumber()
                    ? metrics.path("evac_completion_time").asText() + "s" : "未知";
            facts.add("output.json 最终指标：撤离完成时间 " + evac
                    + "，失能 " + metrics.path("incapacitated_count").asInt()
                    + "，停滞 " + metrics.path("stuck_agent_count").asInt()
                    + "，平均等待 " + metrics.path("avg_waiting_steps").asText("未知") + " 步"
                    + "，未完成=" + metrics.path("incomplete").asBoolean(false)
                    + "，累计改道=" + fm.path("rerouteTotal").asInt());
            out.put("metricsSource", "output.json");
        } else {
            out.putNull("finalMetrics");
            out.put("metricsSource", "live_digest");
            JsonNode dv = out.get("derived");
            if (dv instanceof ObjectNode) ((ObjectNode) dv).put("hasFinalMetrics", false);
            facts.add("尚无 output.json 最终指标（仿真未收尾/未保存）：禁止编造撤离完成时间、失能统计等最终指标");
        }

        // ---- 干预记录聚合 ----
        ObjectNode iv = out.putObject("interventions");
        int total = 0;
        int applied = 0;
        int notApplied = 0;
        int malformed = 0;
        Map<String, Integer> byType = new LinkedHashMap<>();
        List<ObjectNode> recent = new ArrayList<>();
        if (interventionLines != null) {
            for (String line : interventionLines) {
                if (line == null || line.trim().isEmpty()) continue;
                try {
                    JsonNode n = MAPPER.readTree(line);
                    if (n == null || !n.isObject()) {
                        malformed++;
                        continue;
                    }
                    total++;
                    String type = n.path("type").asText("unknown");
                    Integer old = byType.get(type);
                    byType.put(type, old == null ? 1 : old + 1);
                    boolean ap = n.path("applied").asBoolean(false);
                    if (ap) applied++; else notApplied++;
                    recent.add(compactIntervention(n));
                } catch (Exception e) {
                    malformed++;
                }
            }
        }
        iv.put("total", total).put("applied", applied).put("notApplied", notApplied).put("malformed", malformed);
        ObjectNode types = iv.putObject("byType");
        for (Map.Entry<String, Integer> e : byType.entrySet()) types.put(e.getKey(), e.getValue());
        ArrayNode rec = iv.putArray("recent");
        int start = Math.max(0, recent.size() - MAX_RECENT_INTERVENTIONS);
        for (int i = start; i < recent.size(); i++) rec.add(recent.get(i));
        if (total == 0) {
            facts.add("干预记录：无（本次运行未下发任何干预）");
        } else {
            StringBuilder ts = new StringBuilder();
            for (Map.Entry<String, Integer> e : byType.entrySet()) {
                if (ts.length() > 0) ts.append("、");
                ts.append(e.getKey()).append("=").append(e.getValue());
            }
            facts.add("干预记录：共 " + total + " 条，applied=true " + applied + " 条，applied=false "
                    + notApplied + " 条；类型分布：" + ts);
        }

        // ---- 指挥员状态 ----
        ObjectNode cm = out.putObject("commander");
        if (commander != null && commander.isObject()) {
            copyIfPresent(commander, cm, "mode", "llmAvailable", "decisions", "actionsApplied",
                    "actionsFailed", "callsUsed", "maxCalls", "inFlight", "lastError");
            if (commander.has("mode")) {
                facts.add("在线指挥：mode=" + commander.path("mode").asText("off")
                        + "，决策 " + commander.path("decisions").asInt(0)
                        + "，落地 " + commander.path("actionsApplied").asInt(0)
                        + "，失败 " + commander.path("actionsFailed").asInt(0));
            }
        } else {
            cm.put("mode", "off");
        }

        // ---- 运行元信息 ----
        JsonNode run = out.path("run");
        boolean finalized = run.path("finalized").asBoolean(false);
        if (!finalized) {
            facts.add("注意：本次运行尚未收尾（finalized=false），复盘为阶段性总结；不得把当前采样描述为最终结果");
        }
        return out;
    }

    private static ObjectNode compactIntervention(JsonNode n) {
        ObjectNode o = MAPPER.createObjectNode();
        copyIfPresent(n, o, "step", "time", "type", "exitId", "exitIndex", "applied", "actor", "module");
        return o;
    }

    private static void copyIfPresent(JsonNode src, ObjectNode dst, String... keys) {
        if (src == null) return;
        for (String k : keys) {
            JsonNode v = src.get(k);
            if (v != null && !v.isMissingNode() && !v.isNull()) dst.set(k, v.deepCopy());
        }
    }
}