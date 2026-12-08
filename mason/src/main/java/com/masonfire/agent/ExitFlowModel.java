package com.masonfire.agent;

/**
 * 出口通行能力模型（V1.1 起为默认疏散语义）。
 *
 * <p>背景：V1.0 的 {@link MovementResolver} 在 agent 进入出口 cell 后只置终态，
 * 不释放 {@code occupancyByCell}，于是出口 cell 被终态 agent 永久占满，
 * 每个出口 cell 只能通过「容量」个人就彻底堵死（实测 3 个双 cell 出口 = 12 人）。
 * 这既不是真实通行能力，也让「疏散是否完成」退化成「出口 cell 容量 × 出口 cell 数」。
 *
 * <p>V1.1 起本模型默认开启（{@code -Dmason.exitflow.enabled=false} 可显式退回 V1.0 语义），
 * 并按通行工程的经验口径给出服务率：
 *
 * <pre>
 *   rate(出口) = specificFlow × width          // 人/秒，specificFlow 默认 1.3 人/(m·s)
 *   tokens(出口) += rate × dt，上限 1.0（不允许跨步攒批，避免瞬时放行失真）
 *   进入出口 cell 需要 1 个 token，取走即通过
 * </pre>
 *
 * <p>因此宽 1.2m 的出口 ≈ 1.56 人/秒，与《建筑设计防火规范》疏散宽度指标的常用取值同量级。
 * 打开本模型时，出口 cell 的占用不再累加（通过即离开），出口通行由 token 速率而非 cell 容量决定。
 *
 * <p>开关：{@code -Dmason.exitflow.enabled=false}（退回 V1.0 容量节流语义）；
 * 比流量：{@code -Dmason.exitflow.specificFlow=1.3}。
 * 实际生效的语义写入 {@code RunManifest.exitFlow}，供指标追溯。
 */
public final class ExitFlowModel {

    private static final double TOKEN_CAP = 1.0;

    private final double[] width;
    private final double[] tokens;
    private final double specificFlow;

    /**
     * @param widthPerExit 按出口序号的宽度（米），下标与 {@code Grid2D.exitIndexAt} 一致
     * @param specificFlow 比流量（人/(米·秒)），&lt;=0 时退回 1.3
     */
    public ExitFlowModel(double[] widthPerExit, double specificFlow) {
        this.width = widthPerExit != null ? widthPerExit.clone() : new double[0];
        this.tokens = new double[this.width.length];
        this.specificFlow = specificFlow > 0 ? specificFlow : 1.3;
    }

    /** 系统属性开关；V1.1 起默认开启，{@code false} 退回 V1.0 容量节流语义。 */
    public static boolean enabledBySystem() {
        return Boolean.parseBoolean(System.getProperty("mason.exitflow.enabled", "true"));
    }

    /** 系统属性比流量，默认 1.3 人/(m·s)。 */
    public static double specificFlowFromSystem() {
        try {
            return Double.parseDouble(System.getProperty("mason.exitflow.specificFlow", "1.3"));
        } catch (NumberFormatException e) {
            return 1.3;
        }
    }

    /** 出口 {@code exitIdx} 的服务率（人/秒）。 */
    public double rateOf(int exitIdx) {
        if (exitIdx < 0 || exitIdx >= width.length) {
            return specificFlow;   // 未知出口：按单位宽度计
        }
        return specificFlow * Math.max(1e-9, width[exitIdx]);
    }

    /**
     * 尝试通过出口：可通行时消费 token 返回 true，否则 false（本步被挡在门外）。
     *
     * <p>token 每步按 {@code rate × dt} 补充，上限 {@link #TOKEN_CAP}：不允许靠空等攒出
     * 多人的瞬时放行，保证通过率始终受服务率约束。
     */
    public boolean tryPass(int exitIdx, double dt) {
        if (exitIdx < 0) {
            return true;
        }
        if (exitIdx >= tokens.length) {
            return true;
        }
        tokens[exitIdx] = Math.min(TOKEN_CAP, tokens[exitIdx] + rateOf(exitIdx) * dt);
        if (tokens[exitIdx] >= 1.0) {
            tokens[exitIdx] -= 1.0;
            return true;
        }
        return false;
    }
}
