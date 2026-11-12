package com.masonfire.agent;

/**
 * §6.2.2 L1 全局流场重算触发（<b>不含</b> L3 Agent 侧紧急重算，后者属 Phase 3）。
 *
 * <p>触发条件（AC-07-06）：
 * <ol>
 *   <li>出口状态变化（新增/关闭出口，含 FR-14/FR-15 动态出口）；</li>
 *   <li>火焰导致可通行性变化（fireBlocked 改变，含 FR-13 extinguish 清除）；</li>
 *   <li>烟气浓度跨 block 阈值（拓扑变化；L2 逐 step 避烟不在此列）；</li>
 *   <li>周期 {@code pathing.recomputeInterval}（默认 50 步）。</li>
 * </ol>
 */
public final class FlowFieldRecomputeTrigger {

    private final int recomputeInterval;
    private final double blockThreshold;
    private int prevBlockedCount = -1;
    private boolean exitChangedFlag;
    private boolean fireBlockedChangedFlag;

    public FlowFieldRecomputeTrigger(int recomputeInterval, double blockThreshold) {
        if (recomputeInterval < 1) {
            throw new IllegalArgumentException("recomputeInterval must be >= 1, got " + recomputeInterval);
        }
        this.recomputeInterval = recomputeInterval;
        this.blockThreshold = blockThreshold;
    }

    /** 出口状态变化（外部在新增/关闭出口时调用）。 */
    public void markExitChanged() {
        exitChangedFlag = true;
    }

    /** 火焰可通行性变化（外部在 fireBlocked 改变时调用）。 */
    public void markFireBlockedChanged() {
        fireBlockedChangedFlag = true;
    }

    /** L1 触发判断：任一条件满足即重算。 */
    public boolean shouldRecompute(int step, double[] smoke) {
        int blocked = countBlocked(smoke);
        if (prevBlockedCount < 0) {
            prevBlockedCount = blocked; // 首次调用统一初始化（无论走哪个触发分支）
            return true; // 首次构建
        }
        if (exitChangedFlag) {
            return true;
        }
        if (fireBlockedChangedFlag) {
            return true;
        }
        if (step % recomputeInterval == 0) {
            return true;
        }
        if (blocked != prevBlockedCount) {
            prevBlockedCount = blocked;
            return true; // 烟气跨 block 阈值，拓扑变化
        }
        return false;
    }

    /** 重算完成后清一次性标志（周期/烟气标志为状态自管理，保留）。 */
    public void onRecomputed() {
        exitChangedFlag = false;
        fireBlockedChangedFlag = false;
    }

    /** 当前被烟气完全阻断的 cell 计数（≥ blockThreshold）。 */
    private int countBlocked(double[] smoke) {
        int c = 0;
        for (double s : smoke) {
            if (s >= blockThreshold) {
                c++;
            }
        }
        return c;
    }
}
