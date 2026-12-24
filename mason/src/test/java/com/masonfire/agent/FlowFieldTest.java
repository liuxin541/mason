package com.masonfire.agent;

import com.masonfire.field.FlowField;
import com.masonfire.field.FlowFieldRecomputeTrigger;
import com.masonfire.field.SmokePenalty;

import com.masonfire.grid.Grid2D;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 流场（FlowField）结构与重算触发（AC-07-06 / AC-07-08 / AC-07-38 / AC-07b-09 / AC-13-04 机制）。
 */
public class FlowFieldTest {

    private final SmokePenalty penalty = new SmokePenalty(500.0, 2000.0, 2.0);

    private static Grid2D corridor5x3() {
        Grid2D g = Grid2D.rectangle(5, 3); // floor: ix 1..3, iy 1
        g.markExitCells("e0", Arrays.asList(new int[]{3, 1}));
        return g;
    }

    @Test
    void costAndDirectionAlongCorridor() {
        Grid2D g = corridor5x3();
        double[] smoke = new double[g.size()];
        FlowField f = new FlowField(g, 0, smoke, penalty);

        assertEquals(0.0f, f.costAt(g.index(3, 1)), 1e-6, "exit cost 0");
        assertEquals(1.0f, f.costAt(g.index(2, 1)), 1e-6);
        assertEquals(2.0f, f.costAt(g.index(1, 1)), 1e-6);
        assertEquals(2, f.directionAt(g.index(2, 1)), "朝出口=东(E=2)");
        assertEquals(2, f.directionAt(g.index(1, 1)));
        assertTrue(f.isReachable(g.index(1, 1)));
    }

    @Test
    void ac_07_38_blockedCellIsBypassed() {
        Grid2D g = Grid2D.rectangle(5, 5); // floor ix,iy 1..3
        g.markExitCells("e0", Arrays.asList(new int[]{3, 1}));
        double[] smoke = new double[g.size()];
        int blocked = g.index(3, 3);
        smoke[blocked] = 2000.0; // >= block -> INF
        FlowField f = new FlowField(g, 0, smoke, penalty);

        assertFalse(f.isReachable(blocked), "阻断 cell 自身不可达");
        assertEquals(-1, f.directionAt(blocked));
        // (2,3) 左侧 cell 不能进入被阻断的 (3,3)，必须向上绕行（北=0）
        assertEquals(0, f.directionAt(g.index(2, 3)));
        // 起点 (1,3) 仍可达（经 (1,2)->(1,1)->... 绕行）
        assertTrue(f.isReachable(g.index(1, 3)));
    }

    @Test
    void ac_07_06_recomputeTriggers_allCovered() {
        double[] zeros = new double[10];

        // 出口状态变化
        FlowFieldRecomputeTrigger t1 = new FlowFieldRecomputeTrigger(50, 2000.0);
        t1.markExitChanged();
        assertTrue(t1.shouldRecompute(0, zeros));

        // 火焰可通行性变化
        FlowFieldRecomputeTrigger t2 = new FlowFieldRecomputeTrigger(50, 2000.0);
        t2.markFireBlockedChanged();
        assertTrue(t2.shouldRecompute(0, zeros));

        // 周期（step % interval == 0）
        FlowFieldRecomputeTrigger t3 = new FlowFieldRecomputeTrigger(50, 2000.0);
        assertTrue(t3.shouldRecompute(0, zeros), "首次构建（prevBlocked<0）");
        t3.onRecomputed();
        assertFalse(t3.shouldRecompute(1, zeros));
        assertFalse(t3.shouldRecompute(49, zeros));
        assertTrue(t3.shouldRecompute(50, zeros), "周期 50 步触发");

        // 烟气跨 block 阈值
        FlowFieldRecomputeTrigger t4 = new FlowFieldRecomputeTrigger(50, 2000.0);
        assertTrue(t4.shouldRecompute(0, zeros));
        t4.onRecomputed();
        assertFalse(t4.shouldRecompute(1, zeros));
        double[] s2 = zeros.clone();
        s2[3] = 2500.0; // 跨阈值
        assertTrue(t4.shouldRecompute(2, s2));
        t4.onRecomputed();
        assertFalse(t4.shouldRecompute(3, s2), "阈值未再变化则不过度重算");
        double[] s3 = s2.clone();
        s3[5] = 3000.0; // 第二次跨阈值
        assertTrue(t4.shouldRecompute(4, s3));
    }

    @Test
    void ac_07b_09_staleSnapshotBetweenRecomputes() {
        // 两次重算之间为过时快照：未触发的步不应重算（L1 周期语义）
        FlowFieldRecomputeTrigger t = new FlowFieldRecomputeTrigger(50, 2000.0);
        assertTrue(t.shouldRecompute(0, new double[10]));
        t.onRecomputed();
        for (int step = 1; step < 50; step++) {
            assertFalse(t.shouldRecompute(step, new double[10]),
                    "step " + step + " 不应重算（快照过时属预期）");
        }
        assertTrue(t.shouldRecompute(50, new double[10]), "step 50 周期触发");
    }

    @Test
    void ac_13_04_mechanism_fireBlockedChangeReroutes() {
        // 模拟 extinguish 清除 / 火焰设置 fireBlocked 后，流场应重算并改道
        Grid2D g = Grid2D.rectangle(5, 5);
        g.markExitCells("e0", Arrays.asList(new int[]{3, 1}));
        double[] smoke = new double[g.size()];
        FlowField f1 = new FlowField(g, 0, smoke, penalty);

        int fireCell = g.index(3, 2);
        g.setFireBlocked(fireCell, true); // 火焰阻断可通行性
        FlowField f2 = new FlowField(g, 0, smoke, penalty);

        assertFalse(f2.isReachable(fireCell), "火焰阻断 cell 在流场中不可达");
        // (3,3) 原本经 (3,2) 南下至出口，现须改道向西 -> 方向改变
        assertNotEquals(f1.directionAt(g.index(3, 3)), f2.directionAt(g.index(3, 3)),
                "fireBlocked 变化应触发流场改道");
    }

    @Test
    void ac_07_08_noPerAgentAstar_fieldIsGlobalSnapshot() {
        // 流场是面向 grid 的全局快照，不持有任何 Agent 列表（无逐 Agent A*）。
        // 仅作结构性断言：构造不抛、出口数一致、生产了 settleOrder。
        Grid2D g = corridor5x3();
        double[] smoke = new double[g.size()];
        FlowField f = new FlowField(g, 0, smoke, penalty);
        assertEquals(0, f.exitIndex());
        assertEquals(-2, f.directionAt(g.index(3, 1)), "出口自身 dir=-2");
        assertTrue(f.settleOrder().length >= 3, "至少 3 个可结算 cell");
    }
}
