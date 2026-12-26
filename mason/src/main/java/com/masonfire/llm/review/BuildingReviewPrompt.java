package com.masonfire.llm.review;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 全楼同场 AI 诊断的提示词：输入是 {@link BuildingReviewDigestBuilder#build} 产出的紧凑事实摘要。
 *
 * <p>输出只作为不可信文本：{@link BuildingReviewParser} 负责白名单规范化（severity/priority 枚举、
 * 长度上限、条数上限），本提示词只是第一道引导。
 */
public final class BuildingReviewPrompt {

    public static final String KIND = "building-review";

    public static final String SYSTEM = String.join("\n",
            "你是建筑消防疏散仿真系统的整楼诊断专家。输入是一栋教学楼的全楼同场摘要 JSON，包含：",
            "totals(四层汇总)、independentFloorRuns(各层独立仿真：有火/烟，含失能人数)、",
            "macroCoupledEstimate(宏观楼梯/首层外门排队近似)、foldedSameSceneSim(四层折展为 2D 单网格的 112 人同场仿真：已关闭火源/烟气和拥堵重选)。",
            "规则：",
            "1. 只能引用摘要里出现的数字与事实，禁止编造摘要没有的数据、出口名或原因；摘要没给的信息写「摘要未提供」。",
            "2. 必须区分 independentFloorRuns（独立逐层、含失能）与 foldedSameSceneSim（同场折展、无烟火）的边界，不能把失能归因到已关闭的烟火之外编造因素，也不能把宏观近似当作仿真结果。",
            "3. obstacles 是每层几何墙体计数，不是疏散障碍事件，禁止把 obstacles 当作瓶颈依据；exitCounts/exitCountsScope 对应全楼同场 112 人的出口分布合计，禁止归到某一单独楼层；keyFacts 已由程序按事实算好，必须优先使用 keyFacts 的表述与归属，禁止改写归属对象（例如不能把「全楼出口使用合计」写成「某层出口使用」）。",
            "4. 指出瓶颈要给出具体数字依据：优先用 independentFloorRuns 的各层失能人数与撤离时间、foldedSameSceneSim 的全楼耗时与 bySourceFloor 首末撤离时间、exitCounts 的出口人数不均（如 68 vs 32 vs 9 vs 3）、macroCoupledEstimate 的宏观增量。",
            "5. 输出只用于人工参考，不能下指令或声称已执行任何干预。",
            "6. 只输出一个 JSON 对象，不要 markdown 代码块，不要任何多余文字。",
            "7. 条数上限：bottlenecks ≤ 3，recommendations ≤ 4，floorNotes ≤ 5；每条尽量简短。建议必须对应本栋楼可操作的环节（出口分流、楼层引导、楼梯/首层通行、烟气与失能热点），不要写「增加演练/加强意识」这类泛泛而谈。",
            "8. 出口建议方向：若 keyFacts 指出最拥挤出口（占比超过 50%），建议必须是分流（把最拥挤出口的部分人流引导到低负载出口），禁止建议增加最拥挤出口的使用或指示；不要编造摘要里没有的出口名称。",
            "",
            "输出 JSON 结构：",
            "{\"severity\":\"info|warning|critical\",\"summary\":\"一句话整楼诊断结论\",",
            "\"bottlenecks\":[{\"area\":\"瓶颈位置/环节\",\"evidence\":\"摘要中的数字依据\",\"impact\":\"影响\"}],",
            "\"recommendations\":[{\"priority\":\"high|medium|low\",\"target\":\"对象/位置\",\"action\":\"只读建议（描述要做什么）\",\"reason\":\"依据\",\"expectedEffect\":\"预期收益\",\"confidence\":0.7}],",
            "\"floorNotes\":[{\"floor\":\"F1|F2|F3|F4|全楼\",\"note\":\"该层观察\"}]}");

    private BuildingReviewPrompt() {
    }

    public static String user(String base, JsonNode digest, String repairError) {
        StringBuilder sb = new StringBuilder();
        sb.append("楼栋标识：").append(base == null ? "teaching-building" : base).append("\n");
        sb.append("全楼摘要（JSON）：\n").append(digest.toString()).append("\n\n");
        if (repairError != null && !repairError.isEmpty()) {
            sb.append("上次输出无法通过解析：").append(repairError).append("\n");
            sb.append("请只输出一个合法 JSON 对象（summary 必填，bottlenecks/recommendations/floorNotes 为数组），不要代码块。\n");
        } else {
            sb.append("请输出整楼诊断 JSON。\n");
        }
        return sb.toString();
    }

    public static com.masonfire.llm.LlmRequest request(String base, JsonNode digest, String repairError) {
        return com.masonfire.llm.LlmRequest
                .of(KIND, 0, SYSTEM, user(base, digest, repairError))
                .withSampling(0.2, 1200);
    }

    /** 规范化后的诊断结果（模型输出永远视为不可信文本）。 */
    public static final class Parsed {
        public final String severity;
        public final String summary;
        public final List<Bottleneck> bottlenecks;
        public final List<Recommendation> recommendations;
        public final List<FloorNote> floorNotes;

        Parsed(String severity, String summary, List<Bottleneck> bottlenecks,
               List<Recommendation> recommendations, List<FloorNote> floorNotes) {
            this.severity = severity;
            this.summary = summary;
            this.bottlenecks = bottlenecks;
            this.recommendations = recommendations;
            this.floorNotes = floorNotes;
        }

        public void writeTo(ObjectNode dst) {
            dst.put("severity", severity);
            dst.put("summary", summary);
            ArrayNode bs = dst.putArray("bottlenecks");
            for (Bottleneck b : bottlenecks) {
                bs.addObject().put("area", b.area).put("evidence", b.evidence).put("impact", b.impact);
            }
            ArrayNode rs = dst.putArray("recommendations");
            for (Recommendation r : recommendations) {
                rs.addObject()
                        .put("priority", r.priority)
                        .put("target", r.target)
                        .put("action", r.action)
                        .put("reason", r.reason)
                        .put("expectedEffect", r.expectedEffect)
                        .put("confidence", r.confidence);
            }
            ArrayNode fs = dst.putArray("floorNotes");
            for (FloorNote f : floorNotes) {
                fs.addObject().put("floor", f.floor).put("note", f.note);
            }
        }
    }

    public static final class Bottleneck {
        public final String area;
        public final String evidence;
        public final String impact;

        Bottleneck(String area, String evidence, String impact) {
            this.area = area;
            this.evidence = evidence;
            this.impact = impact;
        }
    }

    public static final class Recommendation {
        public final String priority;
        public final String target;
        public final String action;
        public final String reason;
        public final String expectedEffect;
        public final double confidence;

        Recommendation(String priority, String target, String action, String reason,
                       String expectedEffect, double confidence) {
            this.priority = priority;
            this.target = target;
            this.action = action;
            this.reason = reason;
            this.expectedEffect = expectedEffect;
            this.confidence = confidence;
        }
    }

    public static final class FloorNote {
        public final String floor;
        public final String note;

        FloorNote(String floor, String note) {
            this.floor = floor;
            this.note = note;
        }
    }

    /** 解析/规范化模型返回；失败时 {@code ok=false} 并带 {@code LLM-006}。 */
    public static final class ParseResult {
        public final boolean ok;
        public final String error;
        public final Parsed parsed;

        private ParseResult(boolean ok, String error, Parsed parsed) {
            this.ok = ok;
            this.error = error;
            this.parsed = parsed;
        }

        public static ParseResult fail(String err) {
            return new ParseResult(false, err, null);
        }

        public static ParseResult ok(Parsed p) {
            return new ParseResult(true, null, p);
        }
    }

    public static final class Parser {
        private static final ObjectMapper MAPPER = new ObjectMapper();
        private static final Set<String> SEVERITIES = new java.util.HashSet<>(java.util.Arrays.asList("info", "warning", "critical"));
        private static final Set<String> PRIORITIES = new java.util.HashSet<>(java.util.Arrays.asList("high", "medium", "low"));
        private static final int MAX_BOTTLENECKS = 3;
        private static final int MAX_RECOMMENDATIONS = 4;
        private static final int MAX_FLOOR_NOTES = 5;

        private Parser() {
        }

        public static ParseResult parse(String content) {
            if (content == null || content.trim().isEmpty()) {
                return ParseResult.fail("LLM-006: 模型返回为空");
            }
            String json = extractObject(content);
            if (json == null) return ParseResult.fail("LLM-006: 模型输出中没有 JSON 对象");
            JsonNode root;
            try {
                root = MAPPER.readTree(json);
            } catch (Exception e) {
                return ParseResult.fail("LLM-006: JSON 解析失败：" + clip(String.valueOf(e.getMessage()), 160));
            }
            if (root == null || !root.isObject()) {
                return ParseResult.fail("LLM-006: 模型输出不是 JSON 对象");
            }
            String summary = text(root, "summary");
            if (summary.isEmpty()) summary = text(root, "situation");
            if (summary.isEmpty()) return ParseResult.fail("LLM-006: 缺少 summary");
            String sev = text(root, "severity").toLowerCase(Locale.ROOT);
            if (!SEVERITIES.contains(sev)) sev = "info";

            List<Bottleneck> bs = new ArrayList<>();
            JsonNode bArr = root.path("bottlenecks");
            if (bArr.isArray()) {
                for (JsonNode b : bArr) {
                    if (bs.size() >= MAX_BOTTLENECKS) break;
                    if (!b.isObject()) continue;
                    String area = clip(text(b, "area"), 120);
                    String evidence = clip(text(b, "evidence"), 300);
                    String impact = clip(text(b, "impact"), 200);
                    if (area.isEmpty() && evidence.isEmpty()) continue;
                    bs.add(new Bottleneck(area, evidence, impact));
                }
            }

            List<Recommendation> rs = new ArrayList<>();
            JsonNode rArr = root.path("recommendations");
            if (rArr.isArray()) {
                for (JsonNode r : rArr) {
                    if (rs.size() >= MAX_RECOMMENDATIONS) break;
                    if (!r.isObject()) continue;
                    String action = clip(text(r, "action"), 240);
                    if (action.isEmpty()) continue;
                    String pri = text(r, "priority").toLowerCase(Locale.ROOT);
                    if (!PRIORITIES.contains(pri)) pri = "medium";
                    double conf = r.path("confidence").asDouble(0.5);
                    if (Double.isNaN(conf) || conf < 0) conf = 0;
                    if (conf > 1) conf = 1;
                    conf = Math.round(conf * 100.0) / 100.0;
                    rs.add(new Recommendation(
                            pri,
                            clip(text(r, "target"), 120),
                            action,
                            clip(text(r, "reason"), 240),
                            clip(text(r, "expectedEffect"), 200),
                            conf));
                }
            }

            List<FloorNote> fs = new ArrayList<>();
            JsonNode fArr = root.path("floorNotes");
            if (fArr.isArray()) {
                for (JsonNode f : fArr) {
                    if (fs.size() >= MAX_FLOOR_NOTES) break;
                    if (!f.isObject()) continue;
                    String note = clip(text(f, "note"), 240);
                    if (note.isEmpty()) continue;
                    String floor = clip(text(f, "floor"), 24);
                    if (floor.isEmpty()) floor = "全楼";
                    fs.add(new FloorNote(floor, note));
                }
            }
            return ParseResult.ok(new Parsed(sev, clip(summary, 400), bs, rs, fs));
        }

        private static String extractObject(String content) {
            String s = content.trim();
            int start = s.indexOf('{');
            int end = s.lastIndexOf('}');
            if (start < 0 || end <= start) return null;
            return s.substring(start, end + 1);
        }

        private static String text(JsonNode o, String key) {
            JsonNode v = o.path(key);
            if (v.isMissingNode() || v.isNull()) return "";
            return v.isTextual() ? v.asText("").trim() : v.asText("").trim();
        }

        private static String clip(String s, int max) {
            if (s == null) return "";
            String t = s.trim();
            return t.length() <= max ? t : t.substring(0, max) + "…";
        }
    }
}