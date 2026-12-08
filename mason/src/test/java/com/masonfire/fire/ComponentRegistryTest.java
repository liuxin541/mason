package com.masonfire.fire;

import com.masonfire.TestFixtures;
import com.masonfire.config.ConfigException;
import com.masonfire.config.ScenarioConfig;
import com.masonfire.core.ComponentWiring;
import com.masonfire.grid.Grid2D;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 构件化 V1.1：注册表装配与依赖校验（TC-UT-101~104）。
 *
 * <p>覆盖三条硬约束：未知构件 MOD-001、版本不符 MOD-002、依赖缺失 MOD-003。
 * 其中 MOD-003 必须"启动期失败"——仿真里静默的错误结果比崩溃更难发现。
 */
class ComponentRegistryTest {

    @Test
    @DisplayName("TC-UT-101 默认构件可按配置装配，id/version 与注册表元信息一致")
    void defaultComponentsLoad() throws Exception {
        Grid2D g = Grid2D.rectangle(5, 5);
        ScenarioConfig c = TestFixtures.config(5, 5, 0.0, "simplified-v1");

        FireModel f = FireModelRegistry.load(g, c);
        assertEquals(FireModelRegistry.DEFAULT_ID, f.id());
        assertEquals(FireModelRegistry.versionOf(f.id()), f.version());

        SmokeModel s = SmokeModelRegistry.load(g, c, f);
        assertEquals(SmokeModelRegistry.DEFAULT_ID, s.id());
        assertTrue(s.isEnabled());

        // 依赖闭包：smoke 需要 fire 能力，火场恒存在 → 通过
        ComponentWiring.validate(c, f, s);
    }

    @Test
    @DisplayName("TC-UT-102 未知构件 → MOD-001；版本不符 → MOD-002")
    void unknownAndVersionMismatch() {
        Grid2D g = Grid2D.rectangle(5, 5);
        ScenarioConfig c = TestFixtures.config(5, 5, 0.0, "simplified-v1");

        ConfigException unknown = assertThrows(ConfigException.class,
                () -> FireModelRegistry.load("no-such-fire", null, g, c));
        assertEquals("MOD-001", unknown.code());

        ConfigException version = assertThrows(ConfigException.class,
                () -> FireModelRegistry.load(FireModelRegistry.DEFAULT_ID, "9.9", g, c));
        assertEquals("MOD-002", version.code());

        ConfigException unknownSmoke = assertThrows(ConfigException.class,
                () -> SmokeModelRegistry.load("no-such-smoke", null, g, c, null));
        assertEquals("MOD-001", unknownSmoke.code());
    }

    @Test
    @DisplayName("TC-UT-103 smoke=none 构件不演算，浓度恒为 0")
    void noneSmokeKeepsZero() throws Exception {
        Grid2D g = Grid2D.rectangle(5, 5);
        ScenarioConfig c = TestFixtures.config(5, 5, 0.0, "none");

        FireModel f = new DefaultFireModel(g, c);
        SmokeModel s = SmokeModelRegistry.load(g, c, f);
        assertEquals(SmokeModel.NONE_ID, s.id());
        assertFalse(s.isEnabled());

        for (int i = 0; i < 10; i++) {
            s.step(0.1);
        }
        for (int i = 0; i < g.size(); i++) {
            assertEquals(0.0, s.concentrationAt(i), "none 构件不应产生任何浓度");
        }
    }

    @Test
    @DisplayName("TC-UT-104 依赖缺失 → MOD-003（启动期失败，不静默放行）")
    void missingDependencyRejected() throws Exception {
        Grid2D g = Grid2D.rectangle(5, 5);
        ScenarioConfig c = TestFixtures.config(5, 5, 0.0, "test-wind-dependent");

        SmokeModelRegistry.register("test-wind-dependent", "1.0", Collections.singletonList("wind"),
                (grid, cfg, fire) -> new DefaultSmokeModel(grid, cfg, fire, false));

        FireModel f = new DefaultFireModel(g, c);
        SmokeModel s = SmokeModelRegistry.load(g, c, f);
        ConfigException e = assertThrows(ConfigException.class, () -> ComponentWiring.validate(c, f, s));
        assertEquals("MOD-003", e.code());
    }
}
