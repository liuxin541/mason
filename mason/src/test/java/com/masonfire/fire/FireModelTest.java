package com.masonfire.fire;

import com.masonfire.core.DivergenceGuard;

import com.masonfire.spi.FireBlockChange;

import com.masonfire.TestFixtures;
import com.masonfire.config.ScenarioConfig;
import com.masonfire.grid.Grid2D;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** FR-03 simplified-fire-v1，TC-UT-003 / TC-UT-004 / AC-03-01~03。 */
class FireModelTest {

    private static final double DT = 0.1;

    private Grid2D linearBelt(int nx) {
        Grid2D g = Grid2D.rectangle(nx, 3);
        return g;
    }

    private ScenarioConfig config(int nx, double spreadRate) {
        ScenarioConfig c = TestFixtures.config(nx, 3, spreadRate, "none");
        c.fireSources.add(TestFixtures.fireSource(2, 1, 1000.0, 0.0));
        return c;
    }

    private FireModel belt(Grid2D g, ScenarioConfig c) {
        FireModel f = new DefaultFireModel(g, c);
        f.clearFuel();
        for (int x = 1; x < g.nx() - 1; x++) {
            f.setFuelLoad(x, 1, 1.0f);
        }
        return f;
    }

    @Test
    @DisplayName("TC-UT-003 / AC-03-01 直线燃料带，spreadRate=1.0/dt=0.1，距 3 cell 在 ≤31 步内点燃")
    void spreadsWithinExpectedSteps() {
        Grid2D g = linearBelt(10);
        ScenarioConfig c = config(10, 1.0);
        FireModel f = belt(g, c);
        int target = g.index(5, 1);
        int ignitedAt = -1;
        for (int step = 0; step <= 31; step++) {
            f.step(step, step * DT);
            if (f.intensityAt(target) > 0f) {
                ignitedAt = step;
                break;
            }
        }
        assertTrue(ignitedAt >= 0, "target cell never ignited");
        assertTrue(ignitedAt <= 31, "ignited at step " + ignitedAt);
    }

    @Test
    @DisplayName("TC-UT-004 / AC-03-02 关闭蔓延后状态不变")
    void spreadRateZeroKeepsState() {
        Grid2D g = linearBelt(10);
        ScenarioConfig c = config(10, 0.0);
        FireModel f = belt(g, c);
        for (int step = 0; step < 50; step++) {
            List<FireBlockChange> changes = f.step(step, step * DT);
            if (step > 0) {
                assertTrue(changes.isEmpty(), "no new fire_block_changed events after step 0");
            }
        }
        int burningCells = 0;
        for (int i = 0; i < g.size(); i++) {
            if (f.intensityAt(i) > 0f) {
                burningCells++;
            }
        }
        assertEquals(1, burningCells, "only the source cell should burn");
        assertEquals(1.0f, f.intensityAt(g.index(2, 1)));
    }

    @Test
    @DisplayName("AC-03-03 / FR-03 参数越界在配置层拒绝（CFG-008）")
    void illegalSpreadRateRejectedByConfig() throws Exception {
        String json = TestFixtures.minimalJson().replace("\"outputs\": {\"metrics\": []}",
                "\"fire\": {\"spreadRate\": -1.0}, \"outputs\": {\"metrics\": []}");
        com.masonfire.config.ConfigException e = assertThrows(
                com.masonfire.config.ConfigException.class, () -> TestFixtures.fromJson(json));
        assertEquals("CFG-008", e.code());
    }

    @Test
    @DisplayName("AC-06-09 / AC-06-10 fireBlocked 只改独立数组并输出 fire_block_changed")
    void fireBlockedEventsAndCellType() {
        Grid2D g = linearBelt(10);
        ScenarioConfig c = config(10, 0.0);
        FireModel f = belt(g, c);
        int idx = g.index(2, 1);
        List<FireBlockChange> changes = f.step(0, 0.0);
        assertEquals(1, changes.size());
        assertEquals(idx, changes.get(0).cellIndex);
        assertTrue(changes.get(0).blocked);
        assertTrue(g.isFireBlocked(idx));
        assertFalse(g.isPassable(idx));
        assertEquals(Grid2D.FLOOR, g.cellTypeAt(idx), "cellType must not be changed");
    }

    @Test
    @DisplayName("FR-03 无可燃物时不蔓延、不报错")
    void noFuelNoSpread() {
        Grid2D g = linearBelt(10);
        ScenarioConfig c = config(10, 1.0);
        FireModel f = new DefaultFireModel(g, c);
        f.clearFuel();
        for (int step = 0; step < 40; step++) {
            f.step(step, step * DT);
        }
        for (int i = 0; i < g.size(); i++) {
            assertEquals(0f, f.intensityAt(i));
        }
    }

    @Test
    @DisplayName("FR-03 火源 startTime 之前不点火")
    void delayedIgnition() {
        Grid2D g = linearBelt(10);
        ScenarioConfig c = TestFixtures.config(10, 3, 0.0, "none");
        c.fireSources.add(TestFixtures.fireSource(2, 1, 1000.0, 1.0));
        FireModel f = belt(g, c);
        f.step(0, 0.0);
        assertEquals(0f, f.intensityAt(g.index(2, 1)));
        f.step(10, 1.0);
        assertEquals(1f, f.intensityAt(g.index(2, 1)));
    }

    @Test
    @DisplayName("FR-13 extinguish 是火焰状态唯一衰减入口")
    void extinguishDecaysIntensity() {
        Grid2D g = linearBelt(10);
        ScenarioConfig c = config(10, 0.0);
        FireModel f = belt(g, c);
        f.step(0, 0.0);
        f.applyExtinguish(2, 1, 0, 1000.0);
        assertEquals(0f, f.intensityAt(g.index(2, 1)));
        f.step(1, 0.1);
        assertFalse(g.isFireBlocked(g.index(2, 1)));
    }

    @Test
    @DisplayName("§6.2.1 整数累加器使用 half-even 取整")
    void halfEvenRounding() {
        assertEquals(2, com.masonfire.spi.FireModel.roundHalfEven(2.5));
        assertEquals(4, com.masonfire.spi.FireModel.roundHalfEven(3.5));
        assertEquals(100, com.masonfire.spi.FireModel.roundHalfEven(1.0 * 1000 * 0.1));
    }

    @Test
    @DisplayName("SIM-001 fireIntensity 非有限/越界时发散判据生效")
    void divergenceGuardOnFire() {
        assertThrows(DivergenceGuard.DivergenceException.class,
                () -> DivergenceGuard.checkFire(new float[]{0f, Float.NaN}));
        assertThrows(DivergenceGuard.DivergenceException.class,
                () -> DivergenceGuard.checkFire(new float[]{1.5f}));
        assertThrows(DivergenceGuard.DivergenceException.class,
                () -> DivergenceGuard.checkFire(new float[]{-0.1f}));
        DivergenceGuard.checkFire(new float[]{0f, 0.5f, 1.0f});
    }
}
