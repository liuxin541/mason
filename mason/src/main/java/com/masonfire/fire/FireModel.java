package com.masonfire.fire;

import com.masonfire.config.ScenarioConfig;
import com.masonfire.grid.Grid2D;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Collections;
import java.util.List;

/**
 * 火焰蔓延构件契约（V1.1 构件化，对应 PRD-PROD §6.1 {@code simplified-fire-v1}）。
 *
 * <p>与 {@code AgentModule}（智能体构件）、{@code FacilityPlugin}（设施构件）并列，
 * 由 {@link FireModelRegistry} 按 {@code $.fire.modelId} 装配，实现可替换。
 *
 * <p>契约约束（所有实现共同遵守）：
 * <ul>
 *   <li>只读环境、只写自身状态；阻断只改 {@code Grid2D.fireBlocked} 独立数组，
 *       <b>绝不改 {@code cellType}</b>（§6.2.12）。</li>
 *   <li>确定性：固定 cell 遍历顺序 {@code iy*nx+ix}，同输入同输出。</li>
 *   <li>每步返回本步产生的 {@code fire_block_changed} 事件，供内核写日志与触发流场重算。</li>
 * </ul>
 */
public interface FireModel {

    /** FR-02：M1 内联燃料来源标识，写入 manifest 说明字段。 */
    String FUEL_SOURCE_ID = "inline-default-v1";

    /** fire_block_changed 事件记录（AC-06-10）。 */
    final class FireBlockChange {
        public final int cellIndex;
        public final boolean blocked;

        public FireBlockChange(int cellIndex, boolean blocked) {
            this.cellIndex = cellIndex;
            this.blocked = blocked;
        }
    }

    /** 稳定构件标识，写入 RunManifest 与 {@code /components}。 */
    String id();

    /** 构件版本；与 {@link FireModelRegistry#API_VERSION} 的兼容性由加载期校验。 */
    String version();

    /** 本构件提供的模拟能力标识（默认 {@code fire}）。 */
    default String capability() {
        return "fire";
    }

    /** 本构件依赖的能力标识集合；缺失时内核抛 {@code MOD-003}。默认无依赖。 */
    default List<String> requires() {
        return Collections.emptyList();
    }

    /** 每步推进；返回本步产生的 fire_block_changed 事件（无变化返回空列表）。 */
    List<FireBlockChange> step(int step, double time);

    /**
     * 设施灭火效果作用入口（FR-13/FR-17）：对 range 内 cell 衰减强度，
     * 并立即重算受影响 cell 的 {@code fireBlocked}（AC-13-04）。
     */
    List<FireBlockChange> applyExtinguish(int originX, int originY, int rangeCells, double magnitudeKW);

    float intensityAt(int index);

    float[] intensity();

    double[] hrr();

    float fuelLoadAt(int index);

    /** FR-02：标记/清除可燃区域。 */
    void setFuelLoad(int ix, int iy, float value);

    void clearFuel();

    /** §6.2.1 指定的 half-even 取整，避免 Math.round 的 half-up 差异（各实现共用）。 */
    static int roundHalfEven(double v) {
        return BigDecimal.valueOf(v).setScale(0, RoundingMode.HALF_EVEN).intValue();
    }
}
