package com.masonfire.agent;

import com.masonfire.field.FlowField;
import com.masonfire.field.DoseField;
import com.masonfire.field.SmokePenalty;

import com.masonfire.grid.Grid2D;

import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 剂量场（DoseField）：沿流场回溯的全场累积暴露剂量（§6.2.2 L1 / §4.6）。
 */
public class DoseFieldTest {

    private final SmokePenalty penalty = new SmokePenalty(500.0, 2000.0, 2.0);

    @Test
    void cumulativeDoseAlongPath() {
        Grid2D g = Grid2D.rectangle(5, 3); // floor ix 1..3, iy 1
        g.markExitCells("e0", Arrays.asList(new int[]{3, 1}));
        double[] smoke = new double[g.size()];
        Arrays.fill(smoke, 100.0); // 恒定浓度
        FlowField f = new FlowField(g, 0, smoke, penalty);
        DoseField d = new DoseField(g, f, smoke);

        assertEquals(0.0f, d.doseAt(g.index(3, 1)), 1e-6, "出口自身剂量 0（路径不含出口 cell）");
        assertEquals(100.0f, d.doseAt(g.index(2, 1)), 1e-6, "起点到出口 = [cell] 之和");
        assertEquals(200.0f, d.doseAt(g.index(1, 1)), 1e-6, "路径 [cell, next] 之和");
    }

    @Test
    void unreachableCellIsNaN() {
        Grid2D g = Grid2D.rectangle(5, 3);
        g.markExitCells("e0", Arrays.asList(new int[]{3, 1}));
        double[] smoke = new double[g.size()];
        Arrays.fill(smoke, 100.0);
        FlowField f = new FlowField(g, 0, smoke, penalty);
        DoseField d = new DoseField(g, f, smoke);

        // 边界 cell 不可通行，从未被结算 -> NaN
        assertTrue(Float.isNaN(d.doseAt(g.index(0, 0))));
        assertTrue(Float.isNaN(d.doseAt(g.index(4, 2))));
    }

    @Test
    void doseReflectsSmokeSnapshot() {
        Grid2D g = Grid2D.rectangle(5, 3);
        g.markExitCells("e0", Arrays.asList(new int[]{3, 1}));
        double[] smoke = new double[g.size()];
        Arrays.fill(smoke, 50.0);
        FlowField f = new FlowField(g, 0, smoke, penalty);
        DoseField d = new DoseField(g, f, smoke);
        // 浓度减半 -> 剂量减半
        assertEquals(50.0f, d.doseAt(g.index(2, 1)), 1e-6);
        assertEquals(100.0f, d.doseAt(g.index(1, 1)), 1e-6);
    }
}
