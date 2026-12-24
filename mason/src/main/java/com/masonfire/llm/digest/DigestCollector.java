package com.masonfire.llm.digest;

import com.masonfire.core.SimContext;
import com.masonfire.spi.StepObserver;

import java.util.ArrayList;
import java.util.List;

/**
 * 局面采样器（V1.3）：实现 {@link StepObserver}，每 {@code sampleEverySteps} 步在步进线程上
 * 构造一份不可变 {@link StateDigest}，并合成「最近事件」与「趋势」。
 *
 * <p>- 采样频率：默认每 5 步（dt=0.1s 时即每 0.5s 仿真时间），成本 O(N)；<br>
 * - 事件：由相邻两次采样的计数差值合成（evacuated / incapacitated / stuck / reroute 的增量，
 *   以及出口集合、广播、停令的变化）；精度是采样粒度，不是逐条 runDir 事件——摘要卡只需要方向与量级；<br>
 * - 趋势：与 {@code trendLagSamples} 次采样之前的那张卡比较；<br>
 * - 并发：{@link #onStep} 在步进线程调用，{@link #latest()} 可被任意线程（LLM 调用线程 / HTTP 线程）读取，
 *   返回的摘要不可变，不存在读写竞争。
 */
public final class DigestCollector implements StepObserver, DigestSource {

    public static final int DEFAULT_SAMPLE_EVERY_STEPS = 5;
    public static final int DEFAULT_HISTORY_SAMPLES = 60;
    public static final int DEFAULT_FLOW_WINDOW_STEPS = 50;
    public static final int DEFAULT_TREND_LAG_SAMPLES = 4;
    private static final int MAX_EVENTS = 12;

    private final int sampleEverySteps;
    private final int historySize;
    private final int flowWindowSteps;
    private final int trendLagSamples;

    private final List<StateDigest> history = new ArrayList<StateDigest>();
    private final List<StateDigest.Event> events = new ArrayList<StateDigest.Event>();
    private volatile StateDigest latest;

    private boolean first = true;
    private int prevEvacuated;
    private int prevIncapacitated;
    private int prevStuck;
    private int prevReroutes;
    private int prevExitSetVersion;
    private int prevGuidanceStep;
    private int prevHoldStep;

    public DigestCollector() {
        this(DEFAULT_SAMPLE_EVERY_STEPS, DEFAULT_HISTORY_SAMPLES, DEFAULT_FLOW_WINDOW_STEPS, DEFAULT_TREND_LAG_SAMPLES);
    }

    public DigestCollector(int sampleEverySteps, int historySize, int flowWindowSteps, int trendLagSamples) {
        this.sampleEverySteps = Math.max(1, sampleEverySteps);
        this.historySize = Math.max(1, historySize);
        this.flowWindowSteps = Math.max(1, flowWindowSteps);
        this.trendLagSamples = Math.max(1, trendLagSamples);
    }

    public int sampleEverySteps() {
        return sampleEverySteps;
    }

    public int flowWindowSteps() {
        return flowWindowSteps;
    }

    @Override
    public void onStep(SimContext ctx) {
        if (ctx.step % sampleEverySteps != 0) {
            return;
        }
        StateDigest base = StateDigestBuilder.build(ctx, flowWindowSteps);
        synchronized (this) {
            if (first) {
                first = false;
            } else {
                addDelta(base.step, "evacuated", base.evacuated - prevEvacuated);
                addDelta(base.step, "incapacitated", base.incapacitated - prevIncapacitated);
                addDelta(base.step, "stuck", base.stuck - prevStuck);
                addDelta(base.step, "reroute", base.totalReroutes - prevReroutes);
                if (base.exitSetVersion != prevExitSetVersion) {
                    events.add(new StateDigest.Event(base.step, "exit_set_changed",
                            "v" + base.exitSetVersion + " activeExits=" + base.activeExits));
                }
                if (base.interventions.guidanceStep != prevGuidanceStep) {
                    if (base.interventions.guidanceExit < 0) {
                        events.add(new StateDigest.Event(base.step, "guidance", "cleared"));
                    } else {
                        events.add(new StateDigest.Event(base.step, "guidance",
                                "exit=" + base.interventions.guidanceExit
                                        + " exit2=" + base.interventions.guidanceExit2
                                        + " quota=" + base.interventions.guidanceQuota));
                    }
                }
                if (base.interventions.orderHoldStep != prevHoldStep) {
                    if (base.interventions.orderHoldSteps <= 0) {
                        events.add(new StateDigest.Event(base.step, "hold_order", "cleared"));
                    } else {
                        events.add(new StateDigest.Event(base.step, "hold_order",
                                "steps=" + base.interventions.orderHoldSteps
                                        + " scope=" + base.interventions.orderHoldScope
                                        + " period=" + base.interventions.orderHoldPeriod
                                        + " stagger=" + base.interventions.orderHoldStagger));
                    }
                }
                while (events.size() > MAX_EVENTS) {
                    events.remove(0);
                }
            }

            StateDigest.Trends trends = StateDigest.Trends.NONE;
            if (history.size() >= trendLagSamples) {
                StateDigest old = history.get(history.size() - trendLagSamples);
                trends = new StateDigest.Trends(base.step - old.step,
                        base.evacuated - old.evacuated,
                        base.incapacitated - old.incapacitated,
                        base.stuck - old.stuck,
                        base.totalReroutes - old.totalReroutes);
            }

            StateDigest full = base.withTrends(trends).withEvents(new ArrayList<StateDigest.Event>(events));
            history.add(full);
            while (history.size() > historySize) {
                history.remove(0);
            }
            latest = full;

            prevEvacuated = base.evacuated;
            prevIncapacitated = base.incapacitated;
            prevStuck = base.stuck;
            prevReroutes = base.totalReroutes;
            prevExitSetVersion = base.exitSetVersion;
            prevGuidanceStep = base.interventions.guidanceStep;
            prevHoldStep = base.interventions.orderHoldStep;
        }
    }

    private void addDelta(int step, String type, int delta) {
        if (delta > 0) {
            events.add(new StateDigest.Event(step, type, "+" + delta));
        }
    }

    /** 最近一次采样（未采过样时为 null）。 */
    public StateDigest latest() {
        return latest;
    }

    /** 历史采样（旧 → 新）。 */
    public synchronized List<StateDigest> history() {
        return new ArrayList<StateDigest>(history);
    }

    /** 最近事件（旧 → 新，最多 12 条）。 */
    public synchronized List<StateDigest.Event> events() {
        return new ArrayList<StateDigest.Event>(events);
    }

    /** 清空（重新加载场景/重置运行前调用）。 */
    public synchronized void reset() {
        history.clear();
        events.clear();
        latest = null;
        first = true;
        prevEvacuated = 0;
        prevIncapacitated = 0;
        prevStuck = 0;
        prevReroutes = 0;
        prevExitSetVersion = 0;
        prevGuidanceStep = -1;
        prevHoldStep = -1;
    }
}