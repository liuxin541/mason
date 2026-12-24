package com.masonfire.llm.command;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.masonfire.llm.LlmClient;
import com.masonfire.llm.LlmConfig;
import com.masonfire.llm.LlmException;
import com.masonfire.llm.LlmReply;
import com.masonfire.llm.LlmRequest;
import com.masonfire.llm.advice.Advice;
import com.masonfire.llm.advice.AdviceParser;
import com.masonfire.llm.digest.DigestCollector;
import com.masonfire.llm.digest.StateDigest;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * V1.3 M4：在线 LLM 指挥员（交互式仿真里的「自动指挥」旁挂服务）。
 *
 * <p>与 {@code AnalystService} 的分工：分析师只读、只出建议、由人采纳；指挥员**自己决定并落地**，
 * 但落地走的仍是既有干预通道（由 {@link Applier} 注入，服务端实现 = controller.applyAdviceAction，
 * 与人工点击同一收口、同一第二遍校验），所以它不是一个能绕过校验的后门。
 *
 * <p>触发是**稀疏**的：只在摘要卡落在 {@code step % everySteps == 0} 的采样步（且 step>0）做决策，
 * 最多 {@code maxActions} 条动作、最多 {@code maxCalls} 次模型调用。三种模式：
 * <ul>
 *   <li>{@code off}：不做事（默认，保证不改变任何既有数值）；</li>
 *   <li>{@code heuristic}：{@link HeuristicCommander} 规则基线，同步决策、立即落地；</li>
 *   <li>{@code llm}：异步调用模型（不阻塞步进线程），应答解析成动作后缓存在 pending，
 *       <b>下一步的 tick 在步进线程上落地</b>——避免 LLM 调用线程与步进线程并发写 SimContext。</li>
 * </ul>
 * 每次决策（含「不干预」与失败）追加一行到 {@code llm-decisions.jsonl}（见 {@link CommanderDecisions}）。
 */
public final class CommanderService implements AutoCloseable {

    public static final String MODE_OFF = "off";
    public static final String MODE_HEURISTIC = "heuristic";
    public static final String MODE_LLM = "llm";

    public static final int DEFAULT_EVERY_STEPS = 10;
    public static final int DEFAULT_MAX_ACTIONS = 2;
    public static final int DEFAULT_MAX_CALLS = 60;

    /** 动作落地回调（由调用方注入；服务端 = controller.applyAdviceAction，无头实验 = InterventionOps）。 */
    public interface Applier {
        /** 在步进线程调用；返回 null 表示成功，否则返回错误码字符串。 */
        String apply(String action, Map<String, String> params);
    }

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final DigestCollector collector;
    private final LlmClient llm;
    private final Path decisionsLog;
    private final Applier applier;
    private final int everySteps;
    private final int maxActions;
    private final int maxCalls;
    private final HeuristicCommander heuristic = new HeuristicCommander();
    private final ExecutorService exec;

    private final AtomicBoolean inFlight = new AtomicBoolean(false);
    private final AtomicReference<PendingLlm> pending = new AtomicReference<PendingLlm>();

    private volatile String mode = MODE_OFF;
    private volatile String lastError;
    private volatile ObjectNode lastDecision;
    private volatile String lastDecisionText = "";
    private volatile boolean closed = false;
    private volatile int lastDecisionStep = -1;
    private volatile int callsUsed = 0;
    private volatile int decisions = 0;
    private volatile int actionsApplied = 0;
    private volatile int actionsFailed = 0;

    /** LLM 应答解析后的待落地决策。 */
    private static final class PendingLlm {
        final int step;
        final List<Advice.Suggestion> suggestions;
        final String situation;
        final long latencyMs;
        final String model;
        final String error;
        final int dropped;

        PendingLlm(int step, List<Advice.Suggestion> suggestions, String situation,
                   long latencyMs, String model, String error, int dropped) {
            this.step = step;
            this.suggestions = suggestions;
            this.situation = situation == null ? "" : situation;
            this.latencyMs = latencyMs;
            this.model = model == null ? "" : model;
            this.error = error;
            this.dropped = dropped;
        }
    }

    public CommanderService(DigestCollector collector, LlmClient llm, Path decisionsLog, Applier applier) {
        this(collector, llm, decisionsLog, applier, DEFAULT_EVERY_STEPS, DEFAULT_MAX_ACTIONS, DEFAULT_MAX_CALLS);
    }

    public CommanderService(DigestCollector collector, LlmClient llm, Path decisionsLog, Applier applier,
                            int everySteps, int maxActions, int maxCalls) {
        this.collector = collector;
        this.llm = llm;
        this.decisionsLog = decisionsLog;
        this.applier = applier;
        this.everySteps = Math.max(1, everySteps);
        this.maxActions = Math.max(1, maxActions);
        this.maxCalls = Math.max(1, maxCalls);
        this.exec = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "mason-llm-commander");
            t.setDaemon(true);
            return t;
        });
    }

    public String mode() {
        return mode;
    }

    public boolean llmAvailable() {
        return llm != null && llm.available();
    }

    public boolean isInFlight() {
        return inFlight.get();
    }

    /**
     * 切换模式：{@code off | heuristic | llm}。
     *
     * @return false 表示模式非法或选择了 llm 但未配置模型（此时模式保持不变并记 lastError）
     */
    public boolean setMode(String m) {
        if (closed) {
            return false;
        }
        String norm = m == null ? MODE_OFF : m.trim().toLowerCase(Locale.ROOT);
        if (!MODE_OFF.equals(norm) && !MODE_HEURISTIC.equals(norm) && !MODE_LLM.equals(norm)) {
            lastError = "未知指挥模式: " + m + "（可选 off|heuristic|llm）";
            return false;
        }
        if (MODE_LLM.equals(norm) && !llmAvailable()) {
            lastError = "LLM 未配置：请在项目根目录 config/llm.properties 写 apiKey（或设置环境变量 " + LlmConfig.ENV_API_KEY + "）后重启服务";
            return false;
        }
        boolean switching = !norm.equals(this.mode);
        this.mode = norm;
        if (switching) {
            lastDecisionStep = -1;
            pending.set(null);
            synchronized (heuristic) {
                heuristic.reset();
            }
            if (!MODE_LLM.equals(norm)) {
                lastError = null;
            }
        }
        return true;
    }

    /**
     * 每步调用（步进线程）：先落地上一轮待执行的 LLM 决策，再判断本步是否到了新的决策点。
     * 任何内部异常都由调用方隔离；本方法自身不向外抛。
     */
    public void tick() {
        if (closed || MODE_OFF.equals(mode)) {
            return;
        }
        applyPending();
        StateDigest d = collector == null ? null : collector.latest();
        if (d == null || d.terminated || d.step <= 0) {
            return;
        }
        if (d.step % everySteps != 0 || d.step == lastDecisionStep) {
            return;
        }
        String m = mode;
        if (MODE_HEURISTIC.equals(m)) {
            lastDecisionStep = d.step;
            List<Advice.Suggestion> sug;
            synchronized (heuristic) {
                sug = heuristic.decide(d);
            }
            if (sug.isEmpty()) {
                return;
            }
            finishDecision(d.step, MODE_HEURISTIC, MODE_HEURISTIC,
                    "规则基线触发（负载失衡分流 / 拥堵停令）", sug, 0L, "", 0, null);
        } else if (MODE_LLM.equals(m)) {
            if (!llmAvailable() || inFlight.get() || callsUsed >= maxCalls) {
                return;
            }
            lastDecisionStep = d.step;
            callsUsed++;
            inFlight.set(true);
            final StateDigest snap = d;
            final String lastText = lastDecisionText;
            try {
                exec.submit(new Runnable() {
                    @Override
                    public void run() {
                        runLlm(snap, lastText);
                    }
                });
            } catch (RuntimeException rejected) {
                inFlight.set(false);
                lastError = "提交分析任务失败: " + rejected.getMessage();
            }
        }
    }

    /** 后台线程：调模型 → 解析 → 放进 pending，等下一步 tick 在步进线程落地。 */
    private void runLlm(StateDigest d, String lastText) {
        long t0 = System.nanoTime();
        try {
            LlmRequest req = CommanderPrompt.request(d, lastText);
            LlmReply reply = llm.complete(req);
            long lat = reply.latencyMs > 0 ? reply.latencyMs : (System.nanoTime() - t0) / 1_000_000L;
            List<String> validExitIds = exitIdsOf(d);
            AdviceParser.Result r = AdviceParser.parse(reply.content, validExitIds);
            if (!r.ok()) {
                lastError = r.error;
                pending.set(new PendingLlm(d.step, Collections.<Advice.Suggestion>emptyList(), "",
                        lat, reply.model, r.error, r.dropped));
                return;
            }
            List<Advice.Suggestion> all = r.advice.suggestions;
            List<Advice.Suggestion> capped = all.size() <= maxActions
                    ? new ArrayList<Advice.Suggestion>(all)
                    : new ArrayList<Advice.Suggestion>(all.subList(0, maxActions));
            lastError = null;
            pending.set(new PendingLlm(d.step, capped, r.advice.situation, lat, reply.model,
                    null, r.dropped + Math.max(0, all.size() - capped.size())));
        } catch (LlmException le) {
            String err = le.code() + ": " + le.getMessage();
            lastError = err;
            pending.set(new PendingLlm(d.step, Collections.<Advice.Suggestion>emptyList(), "",
                    (System.nanoTime() - t0) / 1_000_000L, "", err, 0));
        } catch (RuntimeException re) {
            String err = "LLM-ERR: " + re;
            lastError = err;
            pending.set(new PendingLlm(d.step, Collections.<Advice.Suggestion>emptyList(), "",
                    (System.nanoTime() - t0) / 1_000_000L, "", err, 0));
        } finally {
            inFlight.set(false);
        }
    }

    /** 步进线程：把上一轮 LLM 决策落地并写决策日志。 */
    private void applyPending() {
        PendingLlm p = pending.getAndSet(null);
        if (p == null) {
            return;
        }
        if (p.error != null) {
            decisions++;
            lastDecision = CommanderDecisions.entry(p.step, MODE_LLM, MODE_LLM, "",
                    Collections.<Advice.Suggestion>emptyList(), null, p.dropped, p.latencyMs, p.model, p.error);
            CommanderDecisions.append(decisionsLog, lastDecision);
            lastDecisionText = "第" + p.step + "步 失败（" + p.error + "）";
            return;
        }
        finishDecision(p.step, MODE_LLM, MODE_LLM, p.situation, p.suggestions, p.latencyMs, p.model, p.dropped, null);
    }

    /** 执行动作（步进线程）并写一行决策日志；供 heuristic 与 llm 两条路径共用。 */
    private void finishDecision(int step, String arm, String source, String situation,
                                List<Advice.Suggestion> suggestions,
                                long latencyMs, String model, int dropped, String error) {
        List<Advice.Suggestion> sug = suggestions == null ? Collections.<Advice.Suggestion>emptyList() : suggestions;
        List<String> errs = new ArrayList<String>(sug.size());
        for (Advice.Suggestion s : sug) {
            String err = applier == null ? "SIM-002: 未绑定动作执行器" : applier.apply(s.action, s.params);
            errs.add(err);
            if (err == null) {
                actionsApplied++;
            } else {
                actionsFailed++;
            }
        }
        ObjectNode entry = CommanderDecisions.entry(step, arm, source, situation, sug, errs,
                dropped, latencyMs, model, error);
        decisions++;
        lastDecision = entry;
        CommanderDecisions.append(decisionsLog, entry);
        lastDecisionText = "第" + step + "步 " + CommanderDecisions.summarize(sug);
    }

    /** 给前端/HTTP 的状态快照。 */
    public ObjectNode statusJson() {
        ObjectNode o = MAPPER.createObjectNode();
        o.put("mode", mode);
        o.put("llmAvailable", llmAvailable());
        o.put("everySteps", everySteps);
        o.put("maxActions", maxActions);
        o.put("callsUsed", callsUsed);
        o.put("maxCalls", maxCalls);
        o.put("decisions", decisions);
        o.put("actionsApplied", actionsApplied);
        o.put("actionsFailed", actionsFailed);
        o.put("inFlight", inFlight.get());
        if (lastError != null) {
            o.put("lastError", lastError);
        }
        if (lastDecision != null) {
            o.set("lastDecision", lastDecision);
        }
        return o;
    }

    /** 面向 {@code GET /llm/commander} 的说明性字段（前端据此决定按钮可用性）。 */
    public ObjectNode withHint(ObjectNode base) {
        if (base == null) {
            base = MAPPER.createObjectNode();
        }
        base.put("modes", "off|heuristic|llm");
        if (!llmAvailable()) {
            base.put("hint", "LLM 未配置：heuristic 可用；llm 模式需在 config/llm.properties 写 apiKey（或设置环境变量 " + LlmConfig.ENV_API_KEY + "）后重启服务");
        }
        return base;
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

    @Override
    public void close() {
        closed = true;
        mode = MODE_OFF;
        pending.set(null);
        try {
            exec.shutdownNow();
        } catch (RuntimeException ignored) {
            // ignore
        }
    }
}