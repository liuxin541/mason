package com.masonfire.agent;

import com.masonfire.field.SmokePenalty;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * §6.2.10 烟气惩罚双阈值（AC-07-36/37/38/40）。
 * avoid=500, block=2000, weight=2.0（与 ScenarioConfig.Behavior 默认一致）。
 */
public class SmokePenaltyTest {

    private final SmokePenalty p = new SmokePenalty(500.0, 2000.0, 2.0);

    @Test
    void ac_07_36_belowAvoid_isZero() {
        assertEquals(0.0, p.compute(0.0), 1e-9);
        assertEquals(0.0, p.compute(499.0), 1e-9);
        assertEquals(0.0, p.compute(500.0), 1e-9, "边界 <= avoid 不惩罚");
    }

    @Test
    void ac_07_37_betweenAvoidAndBlock_isLinear() {
        // 中点：2.0 * (1250-500)/(2000-500) = 1.0
        assertEquals(1.0, p.compute(1250.0), 1e-9);
        // 1/4 处：2.0 * (875-500)/1500 = 0.5
        assertEquals(0.5, p.compute(875.0), 1e-9);
    }

    @Test
    void ac_07_38_atOrAboveBlock_isInfinity() {
        assertTrue(p.compute(2000.0) == Double.POSITIVE_INFINITY);
        assertTrue(p.compute(5000.0) == Double.POSITIVE_INFINITY);
        assertTrue(p.isBlocked(2000.0));
    }

    @Test
    void ac_07_40_blockedCellStillEnterable_isBehaviorLayer() {
        // 流场层：被烟气完全阻断的 cell 惩罚为 +INF，寻路应绕过（AC-07-38）。
        assertEquals(Double.POSITIVE_INFINITY, p.compute(2000.0), 1e-9);
        // 「阻断 cell 仍可被 Agent 进入」是行为层（Phase 3）的判定，流场层只负责绕行。
        // 此处确认 isBlocked 与 compute(INF) 口径一致，行为层据此决定可进入性。
        assertTrue(p.isBlocked(2000.0));
        assertFalse(p.isBlocked(1999.0));
    }

    @Test
    void constructor_requiresBlockGreaterThanAvoid() {
        boolean threw = false;
        try {
            new SmokePenalty(2000.0, 500.0, 1.0);
        } catch (IllegalArgumentException e) {
            threw = true;
        }
        assertTrue(threw, "block <= avoid 应抛 CFG-008 对应异常");
    }
}
