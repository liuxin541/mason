package com.masonfire.agent;

import com.masonfire.config.ScenarioConfig;

/**
 * PRD-PROD v2.6 §6.2.10 流场烟气惩罚公式（耦合双阈值）。
 *
 * <pre>
 * smokePenalty(cell) =
 *   if smoke(cell) >= smokeBlockThreshold : +INF   // 完全阻断，流场绕过
 *   else if smoke(cell) <= smokeAvoidThreshold : 0  // 不惩罚
 *   else : smokePenaltyWeight × (smoke - avoid) / (block - avoid)   // 线性
 * </pre>
 *
 * <p>命名空间：阈值同属 {@code behavior}（{@code behavior.smokeAvoidThreshold} /
 * {@code behavior.smokeBlockThreshold}），由 ConfigLoader 启动校验 {@code block > avoid}（CFG-008）。
 */
public final class SmokePenalty {

    /** 流场层完全阻断的代价哨兵（与 {@link FlowField#INF} 对应）。 */
    public static final double INFINITY = Double.POSITIVE_INFINITY;

    private final double avoidThreshold;
    private final double blockThreshold;
    private final double weight;

    public SmokePenalty(double avoidThreshold, double blockThreshold, double weight) {
        if (!(blockThreshold > avoidThreshold)) {
            throw new IllegalArgumentException(
                    "smokeBlockThreshold(" + blockThreshold + ") must be > smokeAvoidThreshold(" + avoidThreshold + ")");
        }
        this.avoidThreshold = avoidThreshold;
        this.blockThreshold = blockThreshold;
        this.weight = weight;
    }

    public static SmokePenalty fromConfig(ScenarioConfig cfg) {
        return new SmokePenalty(cfg.behavior.smokeAvoidThreshold,
                cfg.behavior.smokeBlockThreshold,
                cfg.pathing.smokePenaltyWeight);
    }

    /** AC-07-36 / AC-07-37 / AC-07-38。 */
    public double compute(double smoke) {
        if (smoke >= blockThreshold) {
            return INFINITY;
        }
        if (smoke <= avoidThreshold) {
            return 0.0;
        }
        return weight * (smoke - avoidThreshold) / (blockThreshold - avoidThreshold);
    }

    /** 该 cell 是否被流场层完全阻断（行为层仍可决定进入，AC-07-40）。 */
    public boolean isBlocked(double smoke) {
        return smoke >= blockThreshold;
    }

    /** 惩罚权重（供流场 Dial 桶宽上界计算）。 */
    public double weight() {
        return weight;
    }
}
