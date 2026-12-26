package com.masonfire.llm.debrief;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 仿真复盘（V3-15）的提示词与不可信输出解析。
 *
 * <p>输入是 {@link DebriefDigestBuilder#build} 产出的紧凑事实摘要 JSON；输出由 {@link Parser}
 * 做白名单规范化（verdict/priority 枚举、条数上限、长度上限），所有异常统一为 {@code LLM-006}。
 */
public final class DebriefPrompt {

    public static final String KIND = "debrief";

    public static final String SYSTEM = String.join("\n",
            "你是建筑消防疏散仿真系统的复盘分析专家。输入是一次仿真运行的复盘摘要 JSON，包含：",
            "run(场景/是否收尾/步数/时间/终止原因)、population 与 derived(最新局面采样与撤离率)、exits、congestion、smokeExposure、",
            "finalMetrics(仅当 output.json 存在时才有：撤离完成时间/失能/未完成等)、interventions(干预记录聚合)、",
            "commander(在线指挥 mode/决策/落地/失败)、keyFacts(程序算好的关键事实)、fieldNotes(字段口径说明)。",
            "规则：",
            "1. 只能引用摘要中出现的数字与事实；摘要没给的信息写「摘要未提供」。严禁编造情景、人数、出口名、时间或原因。",
            "2. keyFacts 是程序按事实算好的，必须优先使用其表述与口径；不得把采样值说成最终值，也不得把在线指挥的干预说成已证明因果。",
            "3. 若 finalMetrics 为 null 或 run.finalized=false，必须明确这是「阶段性复盘」，禁止给出/猜测撤离完成时间等最终指标；若引用了疑似最终指标，必须标注口径限制。",
            "4. verdict 只能是 success|partial|failed|inconclusive：只有 population.allEvacuated=true 且失能=0 且 finalMetrics.incomplete=false 才可写 success；失能>0、incomplete=true 或仍有在场人员只能写 partial/failed；数据不足/未收尾写 inconclusive。",
            "5. strengths 必须与 derived 一致且有数字依据：derived.allEvacuated=false 时严禁写「所有人员已撤离/全部撤离成功/已完全撤离」；单条 strengths 必须能对应摘要里的数字，只描述事实观察，严禁写「表明出口选择合理/系统调度有效/某模式更灵活」这类没有对照的因果或优劣推断；严禁写「无干预，系统自动调度有效」。",
            "6. problems 必须给 evidence（摘要里的具体数字/记录）；fieldNotes.recentFlowPerSec 已说明终态 recentFlowPerSec=0 是停止后的采样窗口特性，禁止据此单独判定「出口流量低/利用率低」；在场的 0 也不代表全部撤离，必须看 population.evacuated/incapacitated。",
            "7. recommendations 只写只读建议（不声称已执行），只针对本场景可调运行参数/策略（如出口引导与 quota、封堵出口、停令 hold、协同/默认模块、在线指挥模式 off/heuristic/llm、出口选择），不要建议修改建筑几何（如出口宽度、增设出口、改墙体）这类当前运行不可改的静态属性。",
            "8. nextExperiments 写 1~3 条明确参数化、可度量的下一轮对照实验（写明调哪个参数/模式、比较什么指标，如撤离完成时间/失能人数/撤离率），不要与 recommendations 泛泛重复。",
            "9. 条数上限：strengths ≤ 4，problems ≤ 3，recommendations ≤ 4，nextExperiments ≤ 3；每条尽量简短。",
            "10. 输出只用于科研与人工参考，不能下指令或声称已执行任何干预，也不要输出任何行动代码。",
            "11. 只输出一个 JSON 对象，不要 markdown 代码块，不要任何多余文字。",
            "",
            "输出 JSON 结构：",
            "{\"verdict\":\"success|partial|failed|inconclusive\",\"summary\":\"一句话复盘结论\",",
            "\"strengths\":[\"有效环节\"],",
            "\"problems\":[{\"issue\":\"问题\",\"evidence\":\"摘要数字依据\",\"impact\":\"影响\"}],",
            "\"recommendations\":[{\"priority\":\"high|medium|low\",\"target\":\"对象/位置\",\"action\":\"只读建议\",\"reason\":\"依据\",\"expectedEffect\":\"预期收益\",\"confidence\":0.7}],",
            "\"nextExperiments\":[\"可参数化、可度量的下一轮对照实验（一句话）\"]}");

    private DebriefPrompt() {
    }

    public static String user(JsonNode digest, String repairError) {
        StringBuilder sb = new StringBuilder();
        sb.append("复盘摘要（JSON）：\n").append(digest == null ? "{}" : digest.toString()).append("\n\n");
        if (repairError != null && !repairError.isEmpty()) {
            sb.append("上次输出无法通过解析：").append(repairError).append("\n");
            sb.append("请只输出一个合法 JSON 对象（summary 必填，strengths/problems/recommendations/nextExperiments 为数组），不要代码块。\n");
        } else {
            sb.append("请输出这次仿真运行的复盘 JSON。\n");
        }
        return sb.toString();
    }

    public static com.masonfire.llm.LlmRequest request(JsonNode digest, String repairError) {
        return com.masonfire.llm.LlmRequest
                .of(KIND, 0, SYSTEM, user(digest, repairError))
                .withSampling(0.2, 1100);
    }

    /** 规范化后的复盘结果（模型输出永远视为不可信文本）。 */
    public static final class Parsed {
        public final String verdict;
        public final String summary;
        public final List<String> strengths;
        public final List<Problem> problems;
        public final List<Recommendation> recommendations;
        public final List<String> nextExperiments;

        Parsed(String verdict, String summary, List<String> strengths, List<Problem> problems,
               List<Recommendation> recommendations, List<String> nextExperiments) {
            this.verdict = verdict;
            this.summary = summary;
            this.strengths = strengths;
            this.problems = problems;
            this.recommendations = recommendations;
            this.nextExperiments = nextExperiments;
        }

        public void writeTo(ObjectNode dst) {
            dst.put("verdict", verdict);
            dst.put("summary", summary);
            ArrayNode ss = dst.putArray("strengths");
            for (String s : strengths) ss.add(s);
            ArrayNode ps = dst.putArray("problems");
            for (Problem p : problems) {
                ps.addObject().put("issue", p.issue).put("evidence", p.evidence).put("impact", p.impact);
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
            ArrayNode ns = dst.putArray("nextExperiments");
            for (String s : nextExperiments) ns.add(s);
        }
    }

    public static final class Problem {
        public final String issue;
        public final String evidence;
        public final String impact;

        Problem(String issue, String evidence, String impact) {
            this.issue = issue;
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
        private static final Set<String> VERDICTS = new HashSet<>(Arrays.asList("success", "partial", "failed", "inconclusive"));
        private static final Set<String> PRIORITIES = new HashSet<>(Arrays.asList("high", "medium", "low"));
        /** 运行复盘只针对可调运行参数/策略；建筑几何类静态建议由解析器直接丢弃（模型常无视提示词）。 */
        private static final String[] STATIC_GEOMETRY_TERMS = {
                "出口宽度", "门宽", "门洞宽", "加宽出口", "增设出口", "新增出口", "增加一个出口",
                "增加出口数", "增加出口数量", "增加出口选择", "加开出口", "墙体", "建筑结构",
                "走廊宽度", "建筑几何", "扩建"
        };
        private static final int MAX_STRENGTHS = 4;
        private static final int MAX_PROBLEMS = 3;
        private static final int MAX_RECOMMENDATIONS = 4;
        private static final int MAX_EXPERIMENTS = 3;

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
            if (summary.isEmpty()) summary = text(root, "conclusion");
            if (summary.isEmpty()) summary = text(root, "situation");
            if (summary.isEmpty()) return ParseResult.fail("LLM-006: 缺少 summary");
            String verdict = text(root, "verdict").toLowerCase(Locale.ROOT);
            if (!VERDICTS.contains(verdict)) verdict = "inconclusive";

            List<String> strengths = stringList(root.path("strengths"), MAX_STRENGTHS, 240);

            List<Problem> problems = new ArrayList<>();
            JsonNode pArr = root.path("problems");
            if (pArr.isArray()) {
                for (JsonNode p : pArr) {
                    if (problems.size() >= MAX_PROBLEMS) break;
                    if (!p.isObject()) continue;
                    String issue = clip(text(p, "issue"), 160);
                    String evidence = clip(text(p, "evidence"), 300);
                    String impact = clip(text(p, "impact"), 200);
                    if (issue.isEmpty() && evidence.isEmpty()) continue;
                    problems.add(new Problem(issue, evidence, impact));
                }
            }

            List<Recommendation> recommendations = new ArrayList<>();
            JsonNode rArr = root.path("recommendations");
            if (rArr.isArray()) {
                for (JsonNode r : rArr) {
                    if (recommendations.size() >= MAX_RECOMMENDATIONS) break;
                    if (!r.isObject()) continue;
                    String action = clip(text(r, "action"), 240);
                    if (action.isEmpty()) continue;
                    String target = clip(text(r, "target"), 120);
                    if (mentionsStaticGeometry(action, target)) continue;
                    String pri = text(r, "priority").toLowerCase(Locale.ROOT);
                    if (!PRIORITIES.contains(pri)) pri = "medium";
                    double conf = r.path("confidence").asDouble(0.5);
                    if (Double.isNaN(conf) || conf < 0) conf = 0;
                    if (conf > 1) conf = 1;
                    conf = Math.round(conf * 100.0) / 100.0;
                    recommendations.add(new Recommendation(
                            pri,
                            target,
                            action,
                            clip(text(r, "reason"), 240),
                            clip(text(r, "expectedEffect"), 200),
                            conf));
                }
            }

            List<String> nextExperiments = filterExperiments(stringList(root.path("nextExperiments"), MAX_EXPERIMENTS + 3, 240), MAX_EXPERIMENTS);
            if (nextExperiments.isEmpty()) {
                JsonNode alt = root.path("next_experiments");
                if (alt.isArray()) {
                    nextExperiments = filterExperiments(stringList(alt, MAX_EXPERIMENTS + 3, 240), MAX_EXPERIMENTS);
                }
            }
            return ParseResult.ok(new Parsed(verdict, clip(summary, 400), strengths, problems,
                    recommendations, nextExperiments));
        }

        private static boolean mentionsStaticGeometry(String... parts) {
            if (parts == null) return false;
            StringBuilder sb = new StringBuilder();
            for (String p : parts) if (p != null) sb.append(p);
            String all = sb.toString();
            for (String t : STATIC_GEOMETRY_TERMS) if (all.contains(t)) return true;
            return false;
        }

        private static List<String> filterExperiments(List<String> in, int max) {
            List<String> out = new ArrayList<>();
            for (String s : in) {
                if (out.size() >= max) break;
                if (mentionsStaticGeometry(s)) continue;
                out.add(s);
            }
            return out;
        }

        private static List<String> stringList(JsonNode arr, int max, int clipLen) {
            List<String> out = new ArrayList<>();
            if (arr == null || !arr.isArray()) return out;
            for (JsonNode n : arr) {
                if (out.size() >= max) break;
                String s = "";
                if (n.isTextual()) s = n.asText("").trim();
                else if (n.isObject()) s = text(n, "text");
                s = clip(s, clipLen);
                if (!s.isEmpty()) out.add(s);
            }
            return out;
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
            return v.asText("").trim();
        }

        private static String clip(String s, int max) {
            if (s == null) return "";
            String t = s.trim();
            return t.length() <= max ? t : t.substring(0, max) + "…";
        }
    }
}