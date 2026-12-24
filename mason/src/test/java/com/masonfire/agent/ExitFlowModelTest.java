package com.masonfire.agent;

import com.masonfire.field.ExitFlowModel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 出口通行模型：服务率 = 比流量 × 门宽，token 上限 1.0（不允许跨步攒批）。
 */
class ExitFlowModelTest {

    @Test
    @DisplayName("服务率 = specificFlow × width")
    void rateFollowsWidth() {
        ExitFlowModel m = new ExitFlowModel(new double[]{1.2, 2.4}, 1.3);
        assertEquals(1.56, m.rateOf(0), 1e-9);
        assertEquals(3.12, m.rateOf(1), 1e-9);
        // 未知出口（越界）按单位宽度退回比流量本身
        assertEquals(1.3, m.rateOf(9), 1e-9);
    }

    @Test
    @DisplayName("宽 1.2m 出口在 dt=0.1 下约每 7 步放行 1 人")
    void tokenAccruesPerRate() {
        ExitFlowModel m = new ExitFlowModel(new double[]{1.2}, 1.3);
        int firstPass = -1;
        int passes = 0;
        for (int step = 0; step < 70; step++) {
            if (m.tryPass(0, 0.1)) {
                passes++;
                if (firstPass < 0) {
                    firstPass = step + 1;
                }
            }
        }
        assertEquals(7, firstPass, "1/(1.56/10)≈6.4 → 第 7 步首次放行");
        // 7 秒最多 10 人（1.56 人/秒），允许 ±1 的取整误差
        assertTrue(passes >= 9 && passes <= 11, "70 步放行人数应≈10，实际 " + passes);
    }

    @Test
    @DisplayName("token 上限 1.0：大 dt 不会攒出多人瞬时放行")
    void tokenIsCapped() {
        ExitFlowModel m = new ExitFlowModel(new double[]{1.2}, 1.3);
        assertTrue(m.tryPass(0, 10.0), "首次即放行");
        assertFalse(m.tryPass(0, 0.0), "同一时刻没有第二次放行额度");
    }

    @Test
    @DisplayName("出口序号为负（非出口 cell）不拦截")
    void negativeExitAlwaysPasses() {
        ExitFlowModel m = new ExitFlowModel(new double[]{1.2}, 1.3);
        assertTrue(m.tryPass(-1, 0.1));
    }

    @Test
    @DisplayName("比流量非法时退回 1.3 人/(m·s)")
    void illegalSpecificFlowFallsBack() {
        ExitFlowModel m = new ExitFlowModel(new double[]{1.0}, -5.0);
        assertEquals(1.3, m.rateOf(0), 1e-9);
    }
}
