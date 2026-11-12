package com.masonfire.facility;

/**
 * 设施效果（docs/spec/facility-plugin.md §4）。
 *
 * <p>{@code queryEffect} 必须返回非 null；无效果时返回 {@code active=false} 的实例。
 */
public final class FacilityEffect {

    public final String facilityId;
    public final String effectType;
    public final double magnitude;
    public final String magnitudeUnit;
    public final double range;
    public final boolean active;

    public FacilityEffect(String facilityId, String effectType, double magnitude,
                          String magnitudeUnit, double range, boolean active) {
        this.facilityId = facilityId;
        this.effectType = effectType;
        this.magnitude = magnitude;
        this.magnitudeUnit = magnitudeUnit;
        this.range = range;
        this.active = active;
    }

    /** 无效果占位（active=false），满足「必须返回非 null」的契约。 */
    public static FacilityEffect inactive(String facilityId, String effectType, String magnitudeUnit, double range) {
        return new FacilityEffect(facilityId, effectType, 0.0, magnitudeUnit, range, false);
    }

    public boolean isExtinguish() {
        return "extinguish".equals(effectType);
    }

    public boolean isEscape() {
        return "escape".equals(effectType);
    }

    public boolean isGuide() {
        return "guide".equals(effectType);
    }

    @Override
    public String toString() {
        return "FacilityEffect{" + facilityId + ", " + effectType + ", magnitude=" + magnitude
                + magnitudeUnit + ", range=" + range + ", active=" + active + '}';
    }
}
