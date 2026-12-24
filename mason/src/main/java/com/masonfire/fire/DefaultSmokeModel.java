package com.masonfire.fire;

import com.masonfire.core.DivergenceGuard;

import com.masonfire.config.ScenarioConfig;
import com.masonfire.grid.Direction;
import com.masonfire.grid.Grid2D;

/**
 * 默认烟气蔓延实现 {@code simplified-v1}（PRD-PROD v2.6 §6.1）。
 *
 * <p>显式欧拉 + 双缓冲，4 邻域 N4，边界反射（越界邻居取自身值）：
 * <pre>
 * smoke_new(c) = clamp(
 *   smoke(c) + dt × [ D × Σ(smoke(n) − smoke(c)) − λ × smoke(c) + source(c) ],
 *   0, SMOKE_MAX )
 * </pre>
 * 源项 {@code source(c) = fireIntensity(c) × smokeYield × HRR(c) / cellSizeM²}；
 * {@code smoke.model="none"} 时源项为 0 且浓度恒 0（本实现同时承载 {@code none} 构件，
 * 此时 {@link #id()} 返回 {@code none}）。
 *
 * <p>确定性：全场同步更新（读旧场写新场）、固定 {@code iy*nx+ix} 遍历顺序、
 * 无并行归约；浓度不参与 cell 坐标判定（§6.2.14）。
 */
public final class DefaultSmokeModel implements SmokeModel {

    public static final String ID = "simplified-v1";
    public static final String VERSION = "1.0";

    private final Grid2D grid;
    private final FireModel fire;
    private final ScenarioConfig cfg;
    private final boolean enabled;
    private double[] current;
    private double[] next;

    public DefaultSmokeModel(Grid2D grid, ScenarioConfig cfg, FireModel fire) {
        this(grid, cfg, fire, !SmokeModel.isNoneModel(cfg));
    }

    /** 显式指定是否演算：注册表在装配 {@code none} 构件时传 {@code false}。 */
    public DefaultSmokeModel(Grid2D grid, ScenarioConfig cfg, FireModel fire, boolean enabled) {
        this.grid = grid;
        this.cfg = cfg;
        this.fire = fire;
        this.enabled = enabled;
        this.current = new double[grid.size()];
        this.next = new double[grid.size()];
    }

    @Override
    public String id() {
        return enabled ? ID : SmokeModel.NONE_ID;
    }

    @Override
    public String version() {
        return VERSION;
    }

    @Override
    public boolean isEnabled() {
        return enabled;
    }

    @Override
    public double concentrationAt(int index) {
        return current[index];
    }

    @Override
    public double[] field() {
        return current;
    }

    @Override
    public void step(double dt) {
        if (!enabled) {
            return;
        }
        final double d = cfg.smoke.diffusionCoeff;
        final double lambda = cfg.smoke.decayRate;
        final double yield = cfg.smoke.smokeYield;
        final double smokeMax = cfg.smoke.maxConcentration;
        final double cellSize2 = cfg.grid.cellSizeM * cfg.grid.cellSizeM;
        final float[] intensity = fire.intensity();
        final double[] hrr = fire.hrr();
        final int nx = grid.nx();
        final int ny = grid.ny();

        for (int iy = 0; iy < ny; iy++) {
            for (int ix = 0; ix < nx; ix++) {
                int i = grid.index(ix, iy);
                double c = current[i];
                double laplacian = 0.0;
                for (int dir : Direction.FOUR_NEIGHBORS) {
                    int ax = ix + Direction.dx(dir);
                    int ay = iy + Direction.dy(dir);
                    double nv = grid.inBounds(ax, ay) ? current[grid.index(ax, ay)] : c; // 边界反射
                    laplacian += nv - c;
                }
                double source = intensity[i] * yield * hrr[i] / cellSize2;
                double value = c + dt * (d * laplacian - lambda * c + source);
                if (value < 0.0) {
                    value = 0.0;
                } else if (value > smokeMax) {
                    value = smokeMax;
                }
                next[i] = value;
            }
        }

        double[] old = current;
        current = next;
        next = old;
        DivergenceGuard.checkSmoke(old, current, smokeMax);
    }
}
