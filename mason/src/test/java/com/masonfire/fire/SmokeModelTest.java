package com.masonfire.fire;

import com.masonfire.core.DivergenceGuard;

import com.masonfire.TestFixtures;
import com.masonfire.config.ScenarioConfig;
import com.masonfire.grid.Grid2D;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** FR-04 simplified-v1，TC-UT-005 / TC-UT-006 / TC-RP-001 / SIM-001。 */
class SmokeModelTest {

    private static final double DT = 0.1;

    private ScenarioConfig smokeConfig(String model, boolean withFire) {
        ScenarioConfig c = TestFixtures.config(5, 5, 0.0, model);
        if (withFire) {
            c.fireSources.add(TestFixtures.fireSource(2, 2, 1000.0, 0.0));
        }
        return c;
    }

    private FireModel fire(Grid2D g, ScenarioConfig c) {
        return new DefaultFireModel(g, c);
    }

    private void advance(FireModel f, SmokeModel s, int steps) {
        for (int step = 0; step < steps; step++) {
            f.step(step, step * DT);
            s.step(DT);
        }
    }

    @Test
    @DisplayName("TC-UT-005 / AC-04-01 5×5 中心源，D=0.2/dt=0.1，10 步内相邻 cell 浓度 > 0")
    void diffusesToNeighbor() {
        Grid2D g = Grid2D.rectangle(5, 5);
        ScenarioConfig c = smokeConfig("simplified-v1", true);
        FireModel f = fire(g, c);
        SmokeModel s = new DefaultSmokeModel(g, c, f);
        advance(f, s, 10);
        int center = g.index(2, 2);
        assertTrue(s.concentrationAt(center) > 0.0);
        double neighborMax = 0.0;
        for (int d : com.masonfire.grid.Direction.FOUR_NEIGHBORS) {
            int nx = 2 + com.masonfire.grid.Direction.dx(d);
            int ny = 2 + com.masonfire.grid.Direction.dy(d);
            neighborMax = Math.max(neighborMax, s.concentrationAt(g.index(nx, ny)));
        }
        assertTrue(neighborMax > 0.0, "at least one adjacent cell must have smoke");
    }

    @Test
    @DisplayName("TC-UT-006 / AC-04-02 smoke.model=none 时浓度恒为 0")
    void noneModelKeepsZero() {
        Grid2D g = Grid2D.rectangle(5, 5);
        ScenarioConfig c = smokeConfig("none", true);
        FireModel f = fire(g, c);
        SmokeModel s = new DefaultSmokeModel(g, c, f);
        assertFalse(s.isEnabled());
        advance(f, s, 20);
        for (double v : s.field()) {
            assertEquals(0.0, v);
        }
    }

    @Test
    @DisplayName("AC-04-03 非法模型名在配置层以 CFG-001 拒绝")
    void illegalModelRejected() throws Exception {
        String json = TestFixtures.minimalJson().replace("\"outputs\": {\"metrics\": []}",
                "\"smoke\": {\"model\": \"les-v2\"}, \"outputs\": {\"metrics\": []}");
        com.masonfire.config.ConfigException e = assertThrows(
                com.masonfire.config.ConfigException.class, () -> TestFixtures.fromJson(json));
        assertEquals("CFG-001", e.code());
    }

    @Test
    @DisplayName("TC-RP-001 / AC-04-04 同种子重复运行浓度场完全一致（ε_metric 内）")
    void reproducibleConcentrationField() {
        ScenarioConfig c = smokeConfig("simplified-v1", true);
        Grid2D g1 = Grid2D.rectangle(5, 5);
        FireModel f1 = new DefaultFireModel(g1, c);
        SmokeModel s1 = new DefaultSmokeModel(g1, c, f1);
        advance(f1, s1, 30);

        Grid2D g2 = Grid2D.rectangle(5, 5);
        FireModel f2 = new DefaultFireModel(g2, c);
        SmokeModel s2 = new DefaultSmokeModel(g2, c, f2);
        advance(f2, s2, 30);

        assertArrayEquals(s1.field(), s2.field(), 0.0);
    }

    @Test
    @DisplayName("FR-04 源项耦合 fireIntensity，无火源时全场浓度保持 0")
    void sourceCoupledToFireIntensity() {
        Grid2D g = Grid2D.rectangle(5, 5);
        ScenarioConfig c = smokeConfig("simplified-v1", false);
        FireModel f = fire(g, c);
        SmokeModel s = new DefaultSmokeModel(g, c, f);
        advance(f, s, 30);
        for (double v : s.field()) {
            assertEquals(0.0, v);
        }
    }

    @Test
    @DisplayName("FR-04 启动稳定性上界 dt ≤ 1/(4D+λ)")
    void stabilityBound() {
        ScenarioConfig c = smokeConfig("simplified-v1", false);
        double bound = SmokeModel.stabilityBound(c);
        assertEquals(1.0 / 0.801, bound, 1e-12);
        assertTrue(c.simulation.timeStep <= bound);
    }

    @Test
    @DisplayName("SIM-001 判据 1/2/3：NaN、超 SMOKE_MAX、单步爆炸")
    void divergenceGuardOnSmoke() {
        assertThrows(DivergenceGuard.DivergenceException.class,
                () -> DivergenceGuard.checkSmoke(new double[]{0}, new double[]{Double.NaN}, 1000));
        assertThrows(DivergenceGuard.DivergenceException.class,
                () -> DivergenceGuard.checkSmoke(new double[]{0}, new double[]{1001}, 1000));
        assertThrows(DivergenceGuard.DivergenceException.class,
                () -> DivergenceGuard.checkSmoke(new double[]{0}, new double[]{200}, 1000));
        assertThrows(DivergenceGuard.DivergenceException.class,
                () -> DivergenceGuard.checkSmoke(new double[]{0}, new double[]{-1}, 1000));
        DivergenceGuard.checkSmoke(new double[]{0}, new double[]{50}, 1000);
    }
}
