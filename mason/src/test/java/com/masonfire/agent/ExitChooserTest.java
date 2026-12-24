package com.masonfire.agent;

import com.masonfire.field.FlowFieldSet;

import com.masonfire.grid.Grid2D;
import org.junit.jupiter.api.Test;

import java.util.Collections;

import static org.junit.jupiter.api.Assertions.*;

class ExitChooserTest {

    /** 5x5 矩形，出口 0=(1,2)，出口 1=(3,2)。 */
    private static Grid2D twoExitGrid() {
        Grid2D g = Grid2D.rectangle(5, 5);
        g.markExitCells("e0", Collections.singletonList(new int[]{1, 2}));
        g.markExitCells("e1", Collections.singletonList(new int[]{3, 2}));
        return g;
    }

    @Test
    void choosesLowerCostExit() {
        Grid2D g = twoExitGrid();
        // agent 在 (2,2)：到两出口都是 1 cell，cost 相同 → tie-break exitIndex 0
        double[] smoke = new double[g.size()];
        FlowFieldSet set = new FlowFieldSet(g, configNoFire(), smoke, 0);
        ExitChooser ch = new ExitChooser(1.0, 0.0, 0.0, 1e-6, 30000.0, 0.5);
        int chosen = ch.choose(set, g.index(2, 2));
        assertEquals(0, chosen);
    }

    @Test
    void picksCloserExit() {
        // 7x5：出口 0=(1,2) 距 agent(3,2) 为 2；出口 1=(5,2) 距 agent 为 2 → tie
        // 改用 agent=(2,2)：到出口 0 为 1，到出口 1 为 3
        Grid2D g = Grid2D.rectangle(7, 5);
        g.markExitCells("e0", java.util.Collections.singletonList(new int[]{1, 2}));
        g.markExitCells("e1", java.util.Collections.singletonList(new int[]{5, 2}));
        double[] smoke = new double[g.size()];
        FlowFieldSet set = new FlowFieldSet(g, configNoFire(), smoke, 0);
        ExitChooser ch = new ExitChooser(1.0, 0.0, 0.0, 1e-6, 30000.0, 0.5);
        int chosen = ch.choose(set, g.index(2, 2));
        assertEquals(0, chosen); // 出口 0 近
    }

    @Test
    void unreachableExitExcluded() {
        Grid2D g = Grid2D.rectangle(7, 5);
        g.markExitCells("e0", Collections.singletonList(new int[]{1, 2}));
        g.markExitCells("e1", Collections.singletonList(new int[]{5, 2}));
        // 封死中间通道
        g.setCellTypeAt(g.index(3, 2), Grid2D.IMPASSABLE);
        double[] smoke = new double[g.size()];
        FlowFieldSet set = new FlowFieldSet(g, configNoFire(), smoke, 0);
        ExitChooser ch = new ExitChooser(1.0, 0.0, 0.0, 1e-6, 30000.0, 0.5);
        int chosen = ch.choose(set, g.index(2, 2));
        assertEquals(0, chosen);
    }

    private static com.masonfire.config.ScenarioConfig configNoFire() {
        com.masonfire.config.ScenarioConfig c = new com.masonfire.config.ScenarioConfig();
        c.behavior = new com.masonfire.config.ScenarioConfig.Behavior();
        c.pathing = new com.masonfire.config.ScenarioConfig.Pathing();
        c.fire = new com.masonfire.config.ScenarioConfig.Fire();
        return c;
    }
}
