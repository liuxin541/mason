package com.masonfire.core;

import com.masonfire.TestFixtures;
import com.masonfire.config.ConfigLoader;
import com.masonfire.config.ScenarioConfig;
import com.masonfire.grid.Grid2D;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 步数预算体检（AC-M1-27）。
 *
 * <p>这条用例的意义：BIM 场景曾经用 M1 的 200 步预算跑一层楼（实需 676 步），
 * 结果永远 timeout、看着像"跑不动"。预算从"手填魔法数"变成"可解释的参考值"。
 */
class StepBudgetTest {

    @Test
    @DisplayName("AC-M1-27a: 参考步数 = 曼哈顿最长路程 / 每步位移 × 松弛，BIM 1F 约 780 步")
    void estimatesFromGeometry() throws Exception {
        // 10×10 @0.5 m：最长路程 10 m，每步 1.2×0.1=0.12 m → 83.3 步，×1.6 ≈ 133
        ScenarioConfig small = new ConfigLoader().load(
                TestFixtures.minimalJson().getBytes(java.nio.charset.StandardCharsets.UTF_8), "t");
        assertEquals(133, StepBudget.estimate(small, Grid2D.rectangle(10, 10)));

        // BIM 1F：80×37 @0.5 m → 58.5 m → 487.5 步 ×1.6 ≈ 780（实测 616 步，参考值偏保守）
        String json = "\"grid\":{\"nx\":80,\"ny\":37,\"cellSizeM\":0.5}";
        ScenarioConfig bimLike = new ConfigLoader().load(
                TestFixtures.minimalJson().replace("\"grid\":{\"nx\":10,\"ny\":10,\"cellSizeM\":0.5}", json)
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8), "t");
        assertEquals(780, StepBudget.estimate(bimLike, Grid2D.rectangle(80, 37)));
    }

    @Test
    @DisplayName("AC-M1-27b: 够不够用按 10% 宽容判定，200 步对 BIM 层必须判不足")
    void sufficiency() {
        assertTrue(StepBudget.sufficient(1500, 780));
        assertTrue(StepBudget.sufficient(702, 780), "临界值留 10% 宽容，不天天报警");
        assertFalse(StepBudget.sufficient(200, 780), "200 步跑 80×37 的楼，必须判为不足");
    }

    @Test
    @DisplayName("AC-M1-27c: 退化输入不抛异常（无网格/无配置回落到下限）")
    void degenerateInputs() {
        assertEquals(StepBudget.MIN, StepBudget.estimate(null, null));
        assertEquals(StepBudget.MIN, StepBudget.estimate(null, Grid2D.rectangle(10, 10)));
    }
}
