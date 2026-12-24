package com.masonfire.experiment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.masonfire.analysis.MetricSnapshot;
import com.masonfire.app.Bootstrap;
import com.masonfire.config.ConfigLoader;
import com.masonfire.config.ScenarioConfig;
import com.masonfire.core.SimContext;
import com.masonfire.core.SimEngine;
import com.masonfire.llm.LlmClient;
import com.masonfire.llm.LlmException;
import com.masonfire.llm.LlmReply;
import com.masonfire.llm.LlmRequest;
import com.masonfire.llm.advice.Advice;
import com.masonfire.llm.advice.AdviceParser;
import com.masonfire.llm.command.CommanderDecisions;
import com.masonfire.llm.command.CommanderPrompt;
import com.masonfire.llm.command.HeuristicCommander;
import com.masonfire.llm.command.InterventionOps;
import com.masonfire.llm.digest.DigestCollector;
import com.masonfire.llm.digest.StateDigest;
import com.masonfire.output.RunManifest;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * V1.3 M4：指挥员三臂对照实验（无指挥 / 启发式规则基线 / LLM 指挥员）。
 *
 * <p>为什么是无头实验而不是网页上点三遍：对照要能复现——同一种子、同一场景、逐位确定性的步进循环，
 * 三臂唯一差别只在「有没有指挥、谁在指挥」。实验循环复刻 {@link SimEngine#run()} 的顺序
 * （init → while(!terminated && steps&lt;maxSteps) step() → finalizeRun()），
 * 每步后读 {@link DigestCollector} 的最新摘要卡，在 {@code step % everySteps == 0} 的采样步上决策：
 * <ul>
 *   <li>{@code none}：不干预（对照基线）；</li>
 *   <li>{@code heuristic}：{@link HeuristicCommander} 两条写死的规则（负载失衡分流 / 拥堵停令）；</li>
 *   <li>{@code llm}：{@link CommanderPrompt} → 模型 → {@link AdviceParser}（同一套白名单/夹紧）→ 最多 2 条动作。</li>
 * </ul>
 * 三臂的动作都经 {@link InterventionOps} 落地（与网页人工干预同一语义）。
 *
 * <p>可复现：LLM 臂的调用默认经 {@code RecordingLlmClient} 录到 {@code <out>/llm-calls.jsonl}；
 * 带 {@code --replay <file>} 重跑时用 {@code ReplayLlmClient} 按请求指纹回放，除耗时外决策与最终指标应逐位一致。
 *
 * <p>用法：
 * <pre>
 * java -cp ... com.masonfire.experiment.CommanderExperiment \
 *   --scenario scenarios/m1/m1-coordinated.json --out runs/commander-experiment \
 *   --arms none,heuristic,llm --every 10 [--module coordinated] [--max-steps 600] [--replay &lt;calls.jsonl&gt;]
 * </pre>
 */
public final class CommanderExperiment {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private CommanderExperiment() {
    }

    /** 单臂结果（同时写入 commander-summary.json）。 */
    public static final class ArmResult {
        public String arm;
        public String source;
        public String module;
        public String status;
        public String terminationReason;
        public int totalAgents;
        public int evacuated;
        public int incapacitated;
        public int stuck;
        public int activeAtEnd;
        public int totalReroutes;
        public int finalStep;
        public double finalTime;
        public double evacFinishTimeSec;
        public double avgWaitingSteps;
        public int decisions;
        public int actionsApplied;
        public int actionsFailed;
        public int llmCalls;
        public long llmLatencyMs;

        public ObjectNode toJson() {
            ObjectNode o = MAPPER.createObjectNode();
            o.put("arm", arm);
            o.put("source", source);
            o.put("module", module);
            o.put("status", status);
            o.put("terminationReason", terminationReason);
            o.put("totalAgents", totalAgents);
            o.put("evacuated", evacuated);
            o.put("incapacitated", incapacitated);
            o.put("stuck", stuck);
            o.put("activeAtEnd", activeAtEnd);
            o.put("totalReroutes", totalReroutes);
            o.put("finalStep", finalStep);
            o.put("finalTime", round3(finalTime));
            o.put("evacFinishTimeSec", round3(evacFinishTimeSec));
            o.put("avgWaitingSteps", round3(avgWaitingSteps));
            o.put("decisions", decisions);
            o.put("actionsApplied", actionsApplied);
            o.put("actionsFailed", actionsFailed);
            o.put("llmCalls", llmCalls);
            o.put("llmLatencyMs", llmLatencyMs);
            return o;
        }
    }

    /**
     * 跑一臂。
     *
     * @param cfg        场景配置（已按 CLI 覆盖过模块/步数）
     * @param outRoot    结果根目录（每次运行一个 runDir）
     * @param logDir     日志目录
     * @param arm        none | heuristic | llm
     * @param everySteps 每隔多少步决策一次
     * @param llm        llm 臂使用的客户端（录制或回放）；none/heuristic 臂传 null
     * @param source     决策来源标签（llm / replay / heuristic）
     */
    public static ArmResult runArm(ScenarioConfig cfg, Path outRoot, Path logDir, String arm,
                                   int everySteps, LlmClient llm, String source) throws Exception {
        String armName = arm == null ? "none" : arm.trim().toLowerCase();
        if (!"none".equals(armName) && !"heuristic".equals(armName) && !"llm".equals(armName)) {
            throw new IllegalArgumentException("未知实验臂: " + arm);
        }
        if ("llm".equals(armName) && (llm == null || !llm.available())) {
            throw new IllegalArgumentException("llm 臂需要一个可用的 LlmClient（未配置 MASON_LLM_API_KEY？）");
        }
        int every = Math.max(1, everySteps);
        final int maxActions = 2;
        ArmResult r = new ArmResult();
        r.arm = armName;
        r.source = source == null ? armName : source;
        r.module = cfg.agents == null ? "" : String.valueOf(cfg.agents.moduleId);
        try (SimContext ctx = Bootstrap.create(cfg, outRoot, "cmd-" + armName, logDir)) {
            DigestCollector collector = new DigestCollector();
            ctx.stepObserver = collector;
            SimEngine engine = new SimEngine(ctx);
            engine.init();

            HeuristicCommander heuristic = new HeuristicCommander();
            Path decisionsFile = ctx.runDir.resolve("llm-decisions.jsonl");
            String lastDecisionText = "";
            int lastDecisionStep = -1;
            int steps = 0;
            int maxSteps = cfg.simulation.maxSteps;

            while (!ctx.terminated && steps < maxSteps) {
                boolean more = engine.step();
                steps++;
                if ("none".equals(armName)) {
                    if (!more) {
                        break;
                    }
                    continue;
                }
                StateDigest d = collector.latest();
                if (d != null && !d.terminated && d.step > 0 && d.step % every == 0 && d.step != lastDecisionStep) {
                    lastDecisionStep = d.step;
                    List<Advice.Suggestion> suggested;
                    String situation;
                    int dropped = 0;
                    long latencyMs = 0L;
                    String model = "";
                    String error = null;
                    if ("heuristic".equals(armName)) {
                        suggested = heuristic.decide(d);
                        situation = "规则基线触发（负载失衡分流 / 拥堵停令）";
                        if (suggested.isEmpty()) {
                            // 规则没触发：不写决策行，避免日志被「空决策」淹没
                            if (!more) {
                                break;
                            }
                            continue;
                        }
                    } else {
                        r.llmCalls++;
                        suggested = Collections.emptyList();
                        situation = "";
                        long t0 = System.nanoTime();
                        try {
                            LlmRequest req = CommanderPrompt.request(d, lastDecisionText);
                            LlmReply reply = llm.complete(req);
                            latencyMs = reply.latencyMs > 0 ? reply.latencyMs : (System.nanoTime() - t0) / 1_000_000L;
                            model = reply.model;
                            AdviceParser.Result pr = AdviceParser.parse(reply.content, exitIdsOf(d));
                            if (!pr.ok()) {
                                error = pr.error;
                                dropped = pr.dropped;
                            } else {
                                situation = pr.advice.situation;
                                List<Advice.Suggestion> all = pr.advice.suggestions;
                                suggested = all.size() <= maxActions
                                        ? new ArrayList<Advice.Suggestion>(all)
                                        : new ArrayList<Advice.Suggestion>(all.subList(0, maxActions));
                                dropped = pr.dropped + Math.max(0, all.size() - maxActions);
                            }
                        } catch (LlmException le) {
                            error = le.code() + ": " + le.getMessage();
                            latencyMs = (System.nanoTime() - t0) / 1_000_000L;
                        } catch (RuntimeException re) {
                            error = "LLM-ERR: " + re;
                            latencyMs = (System.nanoTime() - t0) / 1_000_000L;
                        }
                        r.llmLatencyMs += latencyMs;
                    }

                    // 落地（与网页人工干预同一语义）
                    List<String> errs = new ArrayList<String>(suggested.size());
                    for (Advice.Suggestion s : suggested) {
                        String err = InterventionOps.apply(ctx, s.action, s.params, armName);
                        errs.add(err);
                        if (err == null) {
                            r.actionsApplied++;
                        } else {
                            r.actionsFailed++;
                        }
                    }
                    ObjectNode entry = CommanderDecisions.entry(d.step, armName, r.source, situation,
                            suggested, errs, dropped, latencyMs, model, error);
                    CommanderDecisions.append(decisionsFile, entry);
                    r.decisions++;
                    lastDecisionText = "第" + d.step + "步 " + CommanderDecisions.summarize(suggested);
                }
                if (!more) {
                    break;
                }
            }

            // 收尾前采指标快照（finalizeRun 会 shutdown 模块）
            MetricSnapshot snap = ctx.agentModule == null ? null : ctx.agentModule.metricSnapshot();
            r.totalAgents = snap == null ? 0 : snap.agentCount;
            if (snap != null) {
                long waitSum = 0;
                int maxEvacStep = -1;
                for (int i = 0; i < snap.agentCount; i++) {
                    waitSum += snap.waitingTotal[i];
                    r.totalReroutes += snap.rerouteCount[i];
                    if (snap.incapacitated[i]) {
                        r.incapacitated++;
                    }
                    if (snap.stuck[i]) {
                        r.stuck++;
                    }
                    if (snap.evacuationStep[i] >= 0) {
                        r.evacuated++;
                        if (snap.evacuationStep[i] > maxEvacStep) {
                            maxEvacStep = snap.evacuationStep[i];
                        }
                    }
                }
                r.activeAtEnd = r.totalAgents - r.evacuated - r.incapacitated;
                r.avgWaitingSteps = snap.agentCount == 0 ? 0.0 : (double) waitSum / snap.agentCount;
                r.evacFinishTimeSec = maxEvacStep >= 0 ? maxEvacStep * ctx.dt : -1.0;
            }

            RunManifest mf = engine.finalizeRun();
            r.status = mf.simulationStatus;
            r.terminationReason = mf.terminationReason;
            r.finalStep = mf.finalStep;
            r.finalTime = mf.finalTime;
        }
        return r;
    }

    private static List<String> exitIdsOf(StateDigest d) {
        List<String> ids = new ArrayList<String>();
        if (d.exits != null) {
            for (StateDigest.ExitStat e : d.exits) {
                if (e != null && e.id != null) {
                    ids.add(e.id);
                }
            }
        }
        return ids;
    }

    private static double round3(double v) {
        return Math.round(v * 1000.0) / 1000.0;
    }
}
