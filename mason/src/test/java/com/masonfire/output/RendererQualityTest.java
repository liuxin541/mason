package com.masonfire.output;

import com.masonfire.TestFixtures;
import com.masonfire.config.ConfigLoader;
import com.masonfire.config.ScenarioConfig;
import com.masonfire.core.SimContext;
import com.masonfire.core.SimEngine;
import com.masonfire.fire.DefaultFireModel;
import com.masonfire.fire.DefaultSmokeModel;
import com.masonfire.fire.FireModel;
import com.masonfire.fire.SmokeModel;
import com.masonfire.grid.Grid2D;
import org.junit.jupiter.api.Test;

import java.nio.file.Paths;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * FR-20 可视化性能自适应（AC-20-01 高档位可运行 / AC-20-02 大场景自动降档不崩溃 / AC-20-03 降档后指标一致）。
 */
public class RendererQualityTest {

    // ---- AC-20-01 / 档位与像素比 ----

    @Test
    void baseScaleFollowsQualityTier() {
        assertEquals(4, FrameRenderer.RenderConfig.baseScale("high"));
        assertEquals(2, FrameRenderer.RenderConfig.baseScale("medium"));
        assertEquals(1, FrameRenderer.RenderConfig.baseScale("low"));
        assertEquals(4, FrameRenderer.RenderConfig.baseScale("unknown")); // 默认 high
    }

    @Test
    void pixelRatioScalesEffectiveScale() {
        FrameRenderer.RenderConfig high = new FrameRenderer.RenderConfig("high", 1.0, true, true, 22500, 90000);
        assertEquals(4, high.effectiveScale(20, 20));
        FrameRenderer.RenderConfig high2x = new FrameRenderer.RenderConfig("high", 2.0, true, true, 22500, 90000);
        assertEquals(8, high2x.effectiveScale(20, 20));
        // 像素比下限保护
        FrameRenderer.RenderConfig lowRatio = new FrameRenderer.RenderConfig("low", 0.1, true, true, 22500, 90000);
        assertEquals(1, lowRatio.effectiveScale(20, 20));
    }

    // ---- AC-20-02 大场景自动降档 ----

    @Test
    void smallGridKeepsHighQuality() {
        FrameRenderer.RenderConfig cfg = new FrameRenderer.RenderConfig("high", 1.0, true, true, 22500, 90000);
        // 20x20 = 400 cells << 22500 → high
        assertEquals("high", cfg.appliedQuality(20, 20));
        assertEquals(4, cfg.effectiveScale(20, 20));
    }

    @Test
    void largeGridAutoDowngrades() {
        FrameRenderer.RenderConfig cfg = new FrameRenderer.RenderConfig("high", 1.0, true, true, 22500, 90000);
        // 160x160 = 25600 > 22500 → medium
        assertEquals("medium", cfg.appliedQuality(160, 160));
        // 320x320 = 102400 > 90000 → low
        assertEquals("low", cfg.appliedQuality(320, 320));
        // 关闭自动降档时保持 high
        FrameRenderer.RenderConfig noDown = new FrameRenderer.RenderConfig("high", 1.0, true, false, 22500, 90000);
        assertEquals("high", noDown.appliedQuality(320, 320));
    }

    @Test
    void rendererReportsAppliedQualityAndScale() {
        Grid2D small = Grid2D.rectangle(20, 20);
        FrameRenderer rHi = new FrameRenderer(small, new FrameRenderer.RenderConfig("high", 1.0, true, true, 22500, 90000));
        assertEquals("high", rHi.appliedQuality());
        assertEquals(4, rHi.scale());

        Grid2D big = Grid2D.rectangle(320, 320);
        FrameRenderer rLow = new FrameRenderer(big, new FrameRenderer.RenderConfig("high", 1.0, true, true, 22500, 90000));
        assertEquals("low", rLow.appliedQuality());
        assertEquals(1, rLow.scale());
    }

    @Test
    void largeGridRenderDoesNotThrowAndStaysPure() {
        // 400x400 大场景渲染不应崩溃，且渲染是纯读：不改变网格可通行性
        Grid2D grid = Grid2D.rectangle(400, 400);
        ScenarioConfig cfg = minimalConfig();
        FireModel fire = new DefaultFireModel(grid, cfg);
        SmokeModel smoke = new DefaultSmokeModel(grid, cfg, fire);
        FrameRenderer renderer = new FrameRenderer(grid, new FrameRenderer.RenderConfig("high", 1.0, true, true, 22500, 90000));
        assertTrue(renderer.appliedQuality().equals("low") || renderer.appliedQuality().equals("medium"));
        FrameRenderer.FieldInput in = new FrameRenderer.FieldInput(
                fire.intensity(), smoke.isEnabled(), smoke.field(), (float) cfg.fire.fireBlockThreshold);
        FrameRenderer.FrameStats before = renderer.render(in, 0.0);
        FrameRenderer.FrameStats after = renderer.render(in, 0.0);
        // 纯函数：两次结果一致
        assertEquals(before.firePixels, after.firePixels);
        assertEquals(before.smokePixels, after.smokePixels);
    }

    // ---- AC-20-03 降档后指标一致 ----

    @Test
    void metricsIdenticalAcrossQualityTiers() throws Exception {
        // 同一场景分别用 high / low 渲染，核心仿真指标必须完全一致
        ScenarioConfig base = loadScenario("m1-no-fire.json");

        ScenarioConfig high = loadScenario("m1-no-fire.json");
        high.visualization = new ScenarioConfig.Visualization();
        high.visualization.enabled = true;
        high.visualization.quality = "high";

        ScenarioConfig low = loadScenario("m1-no-fire.json");
        low.visualization = new ScenarioConfig.Visualization();
        low.visualization.enabled = true;
        low.visualization.quality = "low";

        assertEquals(base.agents.count, high.agents.count); // 配置一致性基线

        String metricsHigh = runMetrics(high);
        String metricsLow = runMetrics(low);
        assertEquals(metricsHigh, metricsLow,
                "FR-20: 降档只影响渲染分辨率，不得改变任何仿真指标");
    }

    // ---- helpers ----

    private static ScenarioConfig minimalConfig() {
        ScenarioConfig cfg = new ScenarioConfig();
        cfg.building = new ScenarioConfig.Building();
        cfg.grid = new ScenarioConfig.Grid();
        cfg.fire = new ScenarioConfig.Fire();
        cfg.smoke = new ScenarioConfig.Smoke();
        cfg.agents = new ScenarioConfig.Agents();
        cfg.simulation = new ScenarioConfig.Simulation();
        cfg.normalize(); // 补齐缺省子对象（含 visualization）
        return cfg;
    }

    private static ScenarioConfig loadScenario(String name) throws Exception {
        ConfigLoader loader = new ConfigLoader();
        return loader.load(TestFixtures.scenario(name));
    }

    private static String runMetrics(ScenarioConfig cfg) throws Exception {
        try (SimContext ctx = com.masonfire.app.Bootstrap.create(cfg, Paths.get("target/quality-test"), "q")) {
            new SimEngine(ctx).run();
            return ctx.runWriter.metrics().toString();
        }
    }
}
