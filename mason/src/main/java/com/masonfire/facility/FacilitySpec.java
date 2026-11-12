package com.masonfire.facility;

import com.masonfire.config.ScenarioConfig;
import com.masonfire.grid.Grid2D;

/**
 * 设施运行期规格：ScenarioConfig.Facility 的校验后只读视图。
 *
 * <p>缺省值规则（docs/spec/facility-plugin.md §5）：{@code magnitude} 缺省取 {@code capacity}
 * （capacity 为 0 时按类型取 1 个默认量级），{@code magnitudeUnit} 缺省取类型期望单位，
 * {@code range} 缺省 1 cell。
 */
public final class FacilitySpec {

    public final String facilityId;
    public final String rawType;
    public final FacilityType type;
    public final String effectType;
    public final String magnitudeUnit;
    public final boolean enabled;
    public final int cellIndex;
    public final int ix;
    public final int iy;
    public final double capacity;
    public final double magnitude;
    public final double range;
    public final double activationTime;
    public final double breachSeconds;

    private FacilitySpec(String facilityId, String rawType, FacilityType type, String effectType,
                         String magnitudeUnit, boolean enabled, int cellIndex, int ix, int iy,
                         double capacity, double magnitude, double range,
                         double activationTime, double breachSeconds) {
        this.facilityId = facilityId;
        this.rawType = rawType;
        this.type = type;
        this.effectType = effectType;
        this.magnitudeUnit = magnitudeUnit;
        this.enabled = enabled;
        this.cellIndex = cellIndex;
        this.ix = ix;
        this.iy = iy;
        this.capacity = capacity;
        this.magnitude = magnitude;
        this.range = range;
        this.activationTime = activationTime;
        this.breachSeconds = breachSeconds;
    }

    /** 绑定配置项；调用前 ConfigLoader 已完成校验（类型非空、cell 在界内）。 */
    public static FacilitySpec from(ScenarioConfig.Facility f, FacilityType type, Grid2D grid) {
        double magnitude = f.magnitude != null ? f.magnitude
                : (f.capacity > 0 ? f.capacity : defaultMagnitude(type));
        String unit = f.magnitudeUnit != null ? f.magnitudeUnit : type.expectedUnit();
        return new FacilitySpec(
                f.facilityId, f.type, type, type.effectType(), unit, f.enabled,
                grid.index(f.cell[0], f.cell[1]), f.cell[0], f.cell[1],
                f.capacity, magnitude, f.range,
                f.activationTime, f.breachSeconds);
    }

    private static double defaultMagnitude(FacilityType type) {
        switch (type) {
            case HYDRANT:
                return 100.0; // kW，与 V0.3c 硬编码值一致，保持既有场景行为不变
            case WINDOW:
                return 1.0;   // m
            case RESCUE:
                return 1.0;   // person_per_s
            default:
                return 0.0;
        }
    }

    /** 可用次数（facility_usage 分母）：capacity 表示可重复使用次数，缺省 1 次。 */
    public int availableUses() {
        return capacity > 0 ? (int) Math.max(1, Math.round(capacity)) : 1;
    }
}
