package com.masonfire.core;

import com.masonfire.config.ScenarioConfig;
import com.masonfire.grid.Grid2D;

/**
 * 步数预算体检（V1.2，旁路只读）。
 *
 * <p>为什么需要它：BIM 场景一开始照抄 M1 的 {@code maxSteps=200}，而这层楼一次完整疏散实需
 * ~676 步，于是永远 {@code timeout}、撤离停在 0~15/20，看起来像"BIM 跑不动"。
 * 教训不是"把数字调大"，而是<b>预算要可解释</b>：给出一个从几何与速度推出来的参考值，
 * 让"跑不完"能在开始前被识别，而不是跑完才发现。
 *
 * <p>估算口径（保守上界，不是精确预测）：
 * <pre>
 *   最长路程 ≈ (nx + ny) · cellSize          // 从远端角走到对角出口的曼哈顿距离
 *   每步位移 = baseSpeed · timeStep          // 不考虑烟气减速的理想速度
 *   参考步数 = ceil(最长路程 / 每步位移 · SLACK)
 * </pre>
 * {@link #SLACK} 覆盖烟气减速、绕行与排队；它只用于提示与面板读数，**不参与任何仿真判决**。
 */
public final class StepBudget {

    /** 松弛系数：经验值，覆盖避烟绕行/减速/排队带来的额外步数。 */
    public static final double SLACK = 1.6;

    /** 估值的下限/上限，与 {@code scenario-config.schema.json} 的 maxSteps 取值范围对齐。 */
    public static final int MIN = 100;
    public static final int MAX = 50000;

    private StepBudget() {
    }

    /**
     * 参考步数：这层楼大致需要多少步才能让最远的那个人走出去。
     *
     * @return 落在 [{@value #MIN}, {@value #MAX}] 内的整数；输入退化时返回 {@value #MIN}
     */
    public static int estimate(ScenarioConfig cfg, Grid2D grid) {
        if (cfg == null || grid == null || cfg.simulation == null || cfg.behavior == null) {
            return MIN;
        }
        double cell = cfg.grid != null && cfg.grid.cellSizeM > 0 ? cfg.grid.cellSizeM : 0.5;
        double dist = (grid.nx() + grid.ny()) * cell;
        double speed = cfg.behavior.baseSpeed > 0 ? cfg.behavior.baseSpeed : 1.2;
        double dt = cfg.simulation.timeStep > 0 ? cfg.simulation.timeStep : 0.1;
        double steps = dist / (speed * dt) * SLACK;
        long v = Math.round(steps);
        if (v < MIN) {
            return MIN;
        }
        return (int) Math.min(MAX, v);
    }

    /** 预算是否够用（含 10% 宽容，避免临界值天天报"不足"）。 */
    public static boolean sufficient(int maxSteps, int estimate) {
        return maxSteps >= estimate * 0.9;
    }
}
