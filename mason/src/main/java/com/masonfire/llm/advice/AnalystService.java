package com.masonfire.llm.advice;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.masonfire.llm.LlmClient;
import com.masonfire.llm.LlmException;
import com.masonfire.llm.LlmReply;
import com.masonfire.llm.LlmRequest;
import com.masonfire.llm.digest.DigestCollector;
import com.masonfire.llm.digest.StateDigest;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 实时分析师（V1.3）：读 {@link DigestCollector#latest()} 的局面摘要 → 调 LLM → 解析成
 * {@link Advice}，供前端展示与「一键采纳」。
 *
 * <p>设计要点：
 * <ul>
 *   <li>**只读旁路**：不改任何仿真状态；不阻塞步进线程（{@link #tick()} 只做判断 + 提交异步任务）；</li>
 *   <li>节流：默认墙钟 1.5s 一次；{@code inFlight} 时 {@link #tick()} 直接返回，不排队不堆积；</li>
 *   <li>强制刷新（前端「立即分析」）走 {@link #request(boolean)}：若正在调用则标记 pending，完成后再补一次；</li>
 *   <li>预算：单 run 最多 {@code maxCalls} 次调用，超出后状态 {@code budget_exhausted}，不再发起；</li>
 *   <li>失败不抛：LLM 未配置 → {@code disabled}；调用/解析失败 → {@code error}（带错误码），下次仍可重试；</li>
 *   <li>落盘：每次调用结果追加到 {@code llm-analysis.jsonl}（审计/复盘/采纳率统计）；原始提示词与回答由
 *       {@code RecordingLlmClient} 写到 {@code llm/calls.jsonl}，可用于回放。</li>
 * </ul>
 */
public final class AnalystService implements AutoCloseable {

    public static final int DEFAULT_MAX_CALLS = 60;
    public static final long DEFAULT_MIN_INTERVAL_MS = 1500L;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final DigestCollector collector;
    private final LlmClient llm;
    private final Path analysisLog;
    private final int maxCalls;
    private final long minIntervalMs;
    private final ExecutorService exec;

    private final AtomicBoolean inFlight = new AtomicBoolean(false);
    private final AtomicBoolean pending = new AtomicBoolean(false);
    private final AtomicInteger calls = new AtomicInteger(0);
    private volatile long lastSubmitAtMs;
    private volatile View view;
    private volatile boolean closed;

    /** 对外的只读结果视图。 */
    public static final class View {
        public final boolean enabled;
        /** idle | running | ok | error | budget_exhausted | disabled */
        public final String status;
        public final int step;
        public final long updatedAtMs;
        public final long latencyMs;
        public final String model;
        public final String error;
        public final Advice advice;
        public final int callsUsed;
        public final int droppedSuggestions;

        View(boolean enabled, String status, int step, long updatedAtMs, long latencyMs, String model,
             String error, Advice advice, int callsUsed, int droppedSuggestions) {
            this.enabled = enabled;
            this.status = status;
            this.step = step;
            this.updatedAtMs = updatedAtMs;
            this.latencyMs = latencyMs;
            this.model = model == null ? "" : model;
            this.error = error;
            this.advice = advice;
            this.callsUsed = callsUsed;
            this.droppedSuggestions = droppedSuggestions;
        }

        public ObjectNode toJson() {
            ObjectNode root = MAPPER.createObjectNode();
            root.put("enabled", enabled);
            root.put("status", status);
            root.put("step", step);
            root.put("updatedAtMs", updatedAtMs);
            root.put("latencyMs", latencyMs);
            root.put("model", model);
            if (error == null) {
                root.putNull("error");
            } else {
                root.put("error", error);
            }
            root.put("callsUsed", callsUsed);
            root.put("droppedSuggestions", droppedSuggestions);
            if (advice == null) {
                root.putNull("advice");
            } else {
                root.set("advice", advice.toJson());
            }
            return root;
        }
    }

    public AnalystService(DigestCollector collector, LlmClient llm, Path analysisLog) {
        this(collector, llm, analysisLog, DEFAULT_MAX_CALLS, DEFAULT_MIN_INTERVAL_MS);
    }

    public AnalystService(DigestCollector collector, LlmClient llm, Path analysisLog, int maxCalls, long minIntervalMs) {
        this.collector = collector;
        this.llm = llm;
        this.analysisLog = analysisLog;
        this.maxCalls = Math.max(1, maxCalls);
        this.minIntervalMs = Math.max(0L, minIntervalMs);
        this.exec = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "mason-llm-analyst");
            t.setDaemon(true);
            return t;
        });
        boolean enabled = llm != null && llm.available();
        this.view = new View(enabled, enabled ? "idle" : "disabled", -1, 0L, 0L, "", null, null, 0, 0);
    }

    public boolean available() {
        return !closed && llm != null && llm.available();
    }

    /**
     * 步进线程/定时器调用：距上次发起不足 {@code minIntervalMs} 或正在调用时直接返回。
     * 非阻塞；任何异常都被吞掉（旁路不得影响仿真）。
     */
    public void tick() {
        try {
            if (!available() || inFlight.get()) {
                return;
            }
            long now = System.currentTimeMillis();
            if (now - lastSubmitAtMs < minIntervalMs) {
                return;
            }
            submit();
        } catch (RuntimeException ignored) {
            // 分析旁路异常不影响仿真
        }
    }

    /**
     * 手动触发一次分析（立即分析）。
     *
     * @return false 仅当 LLM 不可用/服务已关闭
     */
    public boolean request(boolean force) {
        if (!available()) {
            return false;
        }
        if (inFlight.get()) {
            pending.set(true);
            return true;
        }
        submit();
        return true;
    }

    private void submit() {
        StateDigest digest = collector == null ? null : collector.latest();
        if (digest == null) {
            return;
        }
        if (calls.get() >= maxCalls) {
            view = new View(true, "budget_exhausted", view.step, System.currentTimeMillis(), 0L, view.model,
                    "达到调用预算上限 " + maxCalls + "（MASON_LLM_MAX_CALLS 可调）", null, calls.get(), 0);
            return;
        }
        if (!inFlight.compareAndSet(false, true)) {
            pending.set(true);
            return;
        }
        calls.incrementAndGet();
        lastSubmitAtMs = System.currentTimeMillis();
        view = new View(true, "running", digest.step, System.currentTimeMillis(), 0L, view.model, null,
                view.advice, calls.get(), view.droppedSuggestions);
        try {
            exec.submit(() -> runOnce(digest));
        } catch (RuntimeException e) {
            inFlight.set(false);
        }
    }

    private void runOnce(StateDigest digest) {
        long t0 = System.currentTimeMillis();
        LlmReply reply = null;
        String error = null;
        Advice advice = null;
        int dropped = 0;
        try {
            LlmRequest req = AdvicePrompt.request(digest);
            reply = llm.complete(req);
            List<String> ids = new ArrayList<String>();
            for (StateDigest.ExitStat e : digest.exits) {
                ids.add(e.id);
            }
            AdviceParser.Result pr = AdviceParser.parse(reply.content, ids);
            if (pr.ok()) {
                advice = pr.advice;
                dropped = pr.dropped;
            } else {
                error = pr.error;
            }
        } catch (LlmException e) {
            error = e.code() + ": " + e.getMessage();
        } catch (RuntimeException e) {
            error = "LLM-009: " + e;
        }
        long latency = System.currentTimeMillis() - t0;
        boolean ok = error == null;
        view = new View(true, ok ? "ok" : "error", digest.step, System.currentTimeMillis(), latency,
                reply == null ? "" : reply.model, error, advice, calls.get(), dropped);
        appendLog(digest, ok, error, latency, advice, dropped);
        inFlight.set(false);
        if (pending.getAndSet(false) && !closed) {
            submit();
        }
    }

    private void appendLog(StateDigest digest, boolean ok, String error, long latency, Advice advice, int dropped) {
        if (analysisLog == null) {
            return;
        }
        try {
            ObjectNode o = MAPPER.createObjectNode();
            o.put("step", digest.step);
            o.put("at", OffsetDateTime.now().format(DateTimeFormatter.ISO_OFFSET_DATE_TIME));
            o.put("ok", ok);
            o.put("latencyMs", latency);
            o.put("model", view.model);
            if (error != null) {
                o.put("error", error);
            }
            if (advice != null) {
                o.put("severity", advice.severity);
                o.put("suggestionCount", advice.suggestions.size());
                ArrayNode acts = o.putArray("actions");
                for (Advice.Suggestion s : advice.suggestions) {
                    acts.add(s.action);
                }
            }
            o.put("droppedSuggestions", dropped);
            if (analysisLog.getParent() != null) {
                Files.createDirectories(analysisLog.getParent());
            }
            Files.write(analysisLog, (MAPPER.writeValueAsString(o) + "\n").getBytes(StandardCharsets.UTF_8),
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            System.err.println("llm analysis log failed: " + e.getMessage());
        }
    }

    public View latest() {
        return view;
    }

    /** 最近一次分析的 JSON（供 {@code GET /llm/advice/latest} 直接输出）。 */
    public ObjectNode latestJson() {
        return view.toJson();
    }

    @Override
    public void close() {
        closed = true;
        pending.set(false);
        exec.shutdownNow();
    }
}