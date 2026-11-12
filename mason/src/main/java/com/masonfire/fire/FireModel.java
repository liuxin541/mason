package com.masonfire.fire;

import com.masonfire.config.ScenarioConfig;
import com.masonfire.grid.Direction;
import com.masonfire.grid.Grid2D;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;

/**
 * FR-03 简化火焰蔓延 {@code simplified-fire-v1}（PRD-PROD v2.6 §6.1）。
 *
 * <p>状态：每 cell 一个 {@code fireIntensity ∈ [0,1]}；FuelMap 提供 fuelLoad ∈ [0,1]。
 * 点火：{@code fireSources[].startTime <= 当前仿真时间} 的 cell 置 1。
 * 传播：整数累加器 {@code igniteCounterMilli += roundHalfEven(spreadRate × 1000 × dt)}，
 * 达到 1000 时按 4 邻域固定顺序 [0,2,4,6] 点燃第一个满足
 * {@code fuelLoad > 0 && fireIntensity == 0} 的邻居，并清零自身计数；
 * cell 枚举顺序固定 {@code iy*nx+ix}。
 *
 * <p>阻断：{@code fireBlocked[cell] = (fireIntensity >= fire.fireBlockThreshold)}，
 * 只改 {@code Grid2D.fireBlocked} 独立数组，绝不改 {@code cellType}（§6.2.12）。
 * 状态变化产生 {@code fire_block_changed} 事件（AC-06-09 / AC-06-10）。
 *
 * <p>M1 的 FR-02 内联 FuelMap：所有静态可通行 cell 默认 fuelLoad=1，
 * 来源标识 {@code inline-default-v1}；冻结 Schema 没有燃料字段，见 M1 挂账登记。
 */
public final class FireModel {

    public static final String FUEL_SOURCE_ID = "inline-default-v1";

    /** fire_block_changed 事件记录（AC-06-10）。 */
    public static final class FireBlockChange {
        public final int cellIndex;
        public final boolean blocked;

        public FireBlockChange(int cellIndex, boolean blocked) {
            this.cellIndex = cellIndex;
            this.blocked = blocked;
        }
    }

    private final Grid2D grid;
    private final ScenarioConfig cfg;
    private final float[] intensity;
    private final float[] fuelLoad;
    /** 每个 cell 的 HRR（kW）：火源自身取配置值，蔓延点燃时继承父 cell。 */
    private final double[] hrr;
    private final int[] igniteCounterMilli;
    private final boolean[] stepBurning;
    private final boolean[] sourceIgnited;
    private final List<FireBlockChange> pendingChanges = new ArrayList<FireBlockChange>();

    public FireModel(Grid2D grid, ScenarioConfig cfg) {
        this.grid = grid;
        this.cfg = cfg;
        int n = grid.size();
        this.intensity = new float[n];
        this.fuelLoad = new float[n];
        this.hrr = new double[n];
        this.igniteCounterMilli = new int[n];
        this.stepBurning = new boolean[n];
        this.sourceIgnited = new boolean[cfg.fireSources.size()];

        // FR-02 内联 FuelMap：与建筑几何对齐（可通行 cell 才有燃料）
        for (int i = 0; i < n; i++) {
            fuelLoad[i] = grid.isStaticallyPassable(i) ? 1.0f : 0.0f;
        }
    }

    /** 每步推进；返回本步产生的 fire_block_changed 事件。 */
    public List<FireBlockChange> step(int step, double time) {
        pendingChanges.clear();

        // 1) 点火（fireSources）
        for (int s = 0; s < cfg.fireSources.size(); s++) {
            if (sourceIgnited[s]) {
                continue;
            }
            ScenarioConfig.FireSource fs = cfg.fireSources.get(s);
            if (fs.startTime <= time + 1e-12) {
                int idx = grid.index(fs.cell[0], fs.cell[1]);
                if (fuelLoad[idx] > 0f) {
                    intensity[idx] = 1.0f;
                    hrr[idx] = fs.heatReleaseRate;
                    sourceIgnited[s] = true;
                }
            }
        }

        // 2) 传播：用步首快照，保证新点燃的 cell 下一步才参与传播
        for (int i = 0; i < intensity.length; i++) {
            stepBurning[i] = intensity[i] > 0f;
        }
        int increment = roundHalfEven(cfg.fire.spreadRate * 1000.0 * cfg.simulation.timeStep);
        if (increment > 0) {
            for (int i = 0; i < intensity.length; i++) {
                if (!stepBurning[i]) {
                    continue;
                }
                igniteCounterMilli[i] += increment;
                if (igniteCounterMilli[i] < 1000) {
                    continue;
                }
                igniteCounterMilli[i] = 0;   // PRD：把自身计数清零
                int x = grid.ix(i);
                int y = grid.iy(i);
                for (int d : Direction.FOUR_NEIGHBORS) {
                    int nx = x + Direction.dx(d);
                    int ny = y + Direction.dy(d);
                    if (!grid.inBounds(nx, ny)) {
                        continue;
                    }
                    int ni = grid.index(nx, ny);
                    if (fuelLoad[ni] > 0f && intensity[ni] == 0f) {
                        intensity[ni] = 1.0f;
                        hrr[ni] = hrr[i];
                        break;              // 同一 cell 每步至多点燃一个邻居
                    }
                }
            }
        }

        // 3) 阻断状态（独立数组，不改 cellType）
        float threshold = (float) cfg.fire.fireBlockThreshold;
        for (int i = 0; i < intensity.length; i++) {
            boolean blocked = intensity[i] >= threshold;
            if (grid.setFireBlocked(i, blocked)) {
                pendingChanges.add(new FireBlockChange(i, blocked));
            }
        }

        DivergenceGuard.checkFire(intensity);
        return pendingChanges;
    }

    /**
     * FR-13/FR-17 设施效果作用于火焰的唯一入口（V0.3 启用，M1 提供实现）。
     * {@code effectType=extinguish, magnitudeUnit=kW}：对 range 内 cell 按
     * {@code fireIntensity -= magnitude / (1000 × (1 + distCells))} 衰减并 clamp。
     *
     * <p>衰减后立即重算受影响 cell 的 {@code fireBlocked}（AC-13-04：强度降到阈值以下须清除阻断
     * 并触发流场重算），返回因此清除/新增的阻断变化；{@code cellType} 一律不变（AC-13-05）。
     */
    public java.util.List<FireBlockChange> applyExtinguish(int originX, int originY, int rangeCells, double magnitudeKW) {
        float threshold = (float) cfg.fire.fireBlockThreshold;
        java.util.List<FireBlockChange> changes = new java.util.ArrayList<FireBlockChange>();
        for (int iy = 0; iy < grid.ny(); iy++) {
            for (int ix = 0; ix < grid.nx(); ix++) {
                int dist = Math.abs(ix - originX) + Math.abs(iy - originY);
                if (dist > rangeCells) {
                    continue;
                }
                int i = grid.index(ix, iy);
                float v = intensity[i] - (float) (magnitudeKW / (1000.0 * (1 + dist)));
                intensity[i] = v < 0f ? 0f : (v > 1f ? 1f : v);
                boolean blocked = intensity[i] >= threshold;
                if (grid.setFireBlocked(i, blocked)) {
                    changes.add(new FireBlockChange(i, blocked));
                }
            }
        }
        DivergenceGuard.checkFire(intensity);
        return changes;
    }

    public float intensityAt(int index) {
        return intensity[index];
    }

    public float[] intensity() {
        return intensity;
    }

    public double[] hrr() {
        return hrr;
    }

    public float fuelLoadAt(int index) {
        return fuelLoad[index];
    }

    /** FR-02：标记/清除可燃区域（M1 默认全楼板可燃，脚本可覆盖）。 */
    public void setFuelLoad(int ix, int iy, float value) {
        fuelLoad[grid.index(ix, iy)] = value;
    }

    public void clearFuel() {
        java.util.Arrays.fill(fuelLoad, 0.0f);
    }

    /** §6.2.1 指定的 half-even 取整，避免 Math.round 的 half-up 差异。 */
    static int roundHalfEven(double v) {
        return BigDecimal.valueOf(v).setScale(0, RoundingMode.HALF_EVEN).intValue();
    }
}
