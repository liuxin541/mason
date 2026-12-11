package com.masonfire.fire;

import com.masonfire.config.ScenarioConfig;

import java.util.Collections;
import java.util.List;

/**
 * 烟气蔓延构件契约（V1.1 构件化，对应 PRD-PROD §6.1 {@code simplified-v1}）。
 *
 * <p>由 {@link SmokeModelRegistry} 按 {@code $.smoke.model} 装配；{@code $.smoke.model="none"}
 * 表示选择"关闭烟气"构件（浓度恒 0、源项为 0），而非删除该字段。
 *
 * <p>契约约束（所有实现共同遵守）：
 * <ul>
 *   <li>消费 {@link FireModel} 的 {@code intensity}/{@code hrr} 作为源项，故声明依赖能力 {@code fire}。</li>
 *   <li>确定性：全场同步更新（读旧场写新场）、固定 {@code iy*nx+ix} 遍历顺序、无并行归约。</li>
 *   <li>浓度不参与 cell 坐标判定（§6.2.14）。</li>
 * </ul>
 */
public interface SmokeModel extends com.masonfire.spi.SmokeModel {

    /** {@code $.smoke.model="none"} 的构件标识。 */
    String NONE_ID = "none";

    String id();

    String version();

    /** 本构件提供的模拟能力标识（默认 {@code smoke}）。 */
    default String capability() {
        return "smoke";
    }

    /** 依赖的能力标识集合：烟气源项来自火场，故默认依赖 {@code fire}。 */
    default List<String> requires() {
        return Collections.singletonList("fire");
    }

    /** 是否实际演算（{@code none} 构件返回 false，浓度恒 0）。 */
    boolean isEnabled();

    double concentrationAt(int index);

    double[] field();

    void step(double dt);

    /**
     * 启动时稳定性上界：显式欧拉 4 邻域要求 {@code dt ≤ 1/(4D + λ)}。
     *
     * <p>该推导与空间离散格式绑定，各构件共用同一上界；若某构件改变差分格式，
     * 须在 {@code init} 期自行复校（见 docs/internal/stage-c6-packaging.md 构件章节）。
     */
    static double stabilityBound(ScenarioConfig cfg) {
        return 1.0 / (4.0 * cfg.smoke.diffusionCoeff + cfg.smoke.decayRate);
    }

    /** 供实现复用：判断配置是否选择"关闭烟气"。 */
    static boolean isNoneModel(ScenarioConfig cfg) {
        return cfg.smoke != null && NONE_ID.equals(cfg.smoke.model);
    }
}
