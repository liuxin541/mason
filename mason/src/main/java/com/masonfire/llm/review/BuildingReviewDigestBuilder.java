package com.masonfire.llm.review;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * 全楼同场 AI 诊断（V1.3+）的摘要构造器：把 {@code /buildingSummary} 的长响应压成一份紧凑、
 * 只含事实的 JSON，交给 LLM 做只读诊断。
 *
 * <p>只做字段筛选与重命名（楼层 {@code L1..L4} / 数字楼层统一成 {@code F1..F4}），不改数值；
 * 模型永远看不到整份 summary 里的冗长字段（出口流量数组等），避免提示词过长与误导。
 */
public final class BuildingReviewDigestBuilder {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private BuildingReviewDigestBuilder() {
    }

    public static ObjectNode build(String base, ObjectNode summary) {
        ObjectNode out = MAPPER.createObjectNode();
        out.put("building", base == null ? "teaching-building" : base);
        ObjectNode notes = out.putObject("fieldNotes");
        notes.put("independentFloorRuns",
                "四层各自独立仿真（含火源/烟气），互不影响；obstacles 是几何墙体计数（障碍格数量），不是疏散障碍事件");
        notes.put("macroCoupledEstimate", "宏观楼梯/首层外门排队近似，不是个体仿真结果");
        notes.put("foldedSameSceneSim",
                "四层折展单网格 112 人同场仿真（火源/烟气与拥堵重选已关闭）；exitCounts 是全楼 112 人出口使用合计，不是单层数据；finalTime/evacCompletionTime 是全楼耗时");
        ArrayNode keyFacts = out.putArray("keyFacts");

        ObjectNode totals = out.putObject("totals");
        JsonNode t = summary.path("totals");
        copyIfPresent(t, totals, "floors", "agents", "evacuated", "incapacitated", "maxEvacCompletionTime", "maxFinalTime");
        if (t.isObject() && t.has("agents")) {
            keyFacts.add("四层独立仿真汇总（含火源/烟气）：" + t.path("agents").asInt() + " 人，已撤离 "
                    + t.path("evacuated").asInt() + "，失能 " + t.path("incapacitated").asInt()
                    + "，最晚撤离完成 " + t.path("maxEvacCompletionTime").asText("未知") + "s");
        }

        ArrayNode floors = out.putArray("independentFloorRuns");
        JsonNode rows = summary.path("floors");
        if (rows.isArray()) {
            for (JsonNode r : rows) {
                ObjectNode fo = floors.addObject();
                String storey = r.path("storey").asText("");
                int n = parseFloorNumber(storey, floors.size());
                fo.put("floor", "F" + n);
                copyIfPresent(r, fo, "agents", "evacuated", "incapacitated", "finalTime", "evacCompletionTime", "obstacles", "exits");
            }
        }

        JsonNode coupled = summary.path("coupled");
        if (coupled != null && coupled.isObject() && !coupled.isEmpty()) {
            ObjectNode c = out.putObject("macroCoupledEstimate");
            c.put("note", "宏观楼梯/首层外门排队近似，不是个体仿真结果");
            copyIfPresent(coupled, c, "model", "evacueesConsidered", "stairMaxWaitSeconds", "groundExitMaxWaitSeconds",
                    "stairALastArrivalF1", "stairBLastArrivalF1", "estimatedBuildingEvacTime", "independentMaxFinalTime", "addedSeconds");
        } else {
            out.putObject("macroCoupledEstimate").put("available", false);
        }

        JsonNode linked = summary.path("linked");
        if (linked != null && linked.isObject() && linked.path("available").asBoolean(false)) {
            ObjectNode l = out.putObject("foldedSameSceneSim");
            l.put("available", true);
            l.put("note", "四层折展为单张 2D 网格的 112 人同场仿真；已关闭火源/烟气，非真 3D");
            copyIfPresent(linked, l, "model", "grid", "agents", "exits", "status", "terminationReason",
                    "finalStep", "finalTime", "evacuated", "incapacitated", "evacCompletionTime", "boundaries");
            ArrayNode byFloor = l.putArray("bySourceFloor");
            JsonNode srcFloors = linked.path("bySourceFloor");
            if (srcFloors.isArray()) {
                for (JsonNode f : srcFloors) {
                    ObjectNode fo = byFloor.addObject();
                    int n = f.path("floor").asInt(byFloor.size());
                    fo.put("floor", "F" + n);
                    copyIfPresent(f, fo, "agents", "evacuated", "firstEvacTime", "lastEvacTime");
                }
            }
            JsonNode exits = linked.path("exitCounts");
            if (exits.isObject()) {
                l.set("exitCounts", exits.deepCopy());
                StringBuilder sb = new StringBuilder();
                int total = 0;
                java.util.Iterator<java.util.Map.Entry<String, JsonNode>> it = exits.fields();
                while (it.hasNext()) {
                    java.util.Map.Entry<String, JsonNode> e = it.next();
                    total += e.getValue().asInt(0);
                }
                it = exits.fields();
                int shown = 0;
                String maxExit = "";
                String minExit = "";
                int maxCnt = -1;
                int minCnt = Integer.MAX_VALUE;
                while (it.hasNext()) {
                    java.util.Map.Entry<String, JsonNode> e = it.next();
                    if (shown++ > 0) sb.append("、");
                    int cnt = e.getValue().asInt(0);
                    sb.append(e.getKey()).append("=").append(cnt).append("人");
                    if (total > 0) {
                        sb.append("（占").append(String.format(java.util.Locale.ROOT, "%.1f", cnt * 100.0 / total)).append("%）");
                    }
                    if (cnt > maxCnt) {
                        maxCnt = cnt;
                        maxExit = e.getKey();
                    }
                    if (cnt < minCnt) {
                        minCnt = cnt;
                        minExit = e.getKey();
                    }
                }
                keyFacts.add("全楼同场出口使用合计（全楼 " + linked.path("agents").asInt() + " 人，统计口径为整栋楼而非单层）：" + sb);
                if (total > 0 && maxCnt > 0 && maxCnt * 100.0 / total > 50.0) {
                    keyFacts.add("出口负载不均：最拥挤出口是 " + maxExit + "（" + maxCnt + " 人，占 "
                            + String.format(java.util.Locale.ROOT, "%.1f", maxCnt * 100.0 / total) + "%），最低是 "
                            + minExit + "（" + minCnt + " 人）；分流方向应把 " + maxExit
                            + " 的部分人流引导到低负载出口，不是增加 " + maxExit + " 的使用");
                }
            }
            l.put("exitCountsScope", "全楼 112 人同场折展仿真的出口使用合计（不是某一层）");
            keyFacts.add("折展全楼同场仿真（" + linked.path("agents").asInt() + " 人，火源/烟气与拥堵重选已关闭）："
                    + linked.path("status").asText("") + "，已撤离 " + linked.path("evacuated").asInt()
                    + "，失能 " + linked.path("incapacitated").asInt() + "，总耗时 "
                    + linked.path("finalTime").asText("未知") + "s");
            JsonNode srcFloorsFacts = linked.path("bySourceFloor");
            if (srcFloorsFacts.isArray() && srcFloorsFacts.size() > 0) {
                StringBuilder fs = new StringBuilder("折展同场按出生楼层（首人撤离→最后一人撤离）：");
                for (int i = 0; i < srcFloorsFacts.size(); i++) {
                    JsonNode f = srcFloorsFacts.get(i);
                    if (i > 0) fs.append("；");
                    fs.append("F").append(f.path("floor").asInt(i + 1)).append(" ")
                            .append(f.path("firstEvacTime").asText("?")).append("s→")
                            .append(f.path("lastEvacTime").asText("?")).append("s");
                }
                keyFacts.add(fs.toString());
            }
            if (coupled.isObject() && coupled.has("estimatedBuildingEvacTime")) {
                keyFacts.add("宏观排队近似（非个体仿真）：估算全楼撤离 " + coupled.path("estimatedBuildingEvacTime").asText()
                        + "s，比独立逐层最晚多 " + coupled.path("addedSeconds").asText("未知") + "s");
            }
        } else {
            ObjectNode l = out.putObject("foldedSameSceneSim");
            l.put("available", false);
        }
        return out;
    }

    private static void copyIfPresent(JsonNode src, ObjectNode dst, String... keys) {
        if (src == null) return;
        for (String k : keys) {
            JsonNode v = src.get(k);
            if (v != null && !v.isMissingNode() && !v.isNull()) dst.set(k, v.deepCopy());
        }
    }

    private static int parseFloorNumber(String storey, int fallback) {
        if (storey != null) {
            String s = storey.trim();
            if (s.matches("(?i)L\\d+")) return Integer.parseInt(s.substring(1));
            if (s.matches("\\d+")) return Integer.parseInt(s);
        }
        return Math.max(1, fallback);
    }
}