package com.masonfire.facility;

/**
 * 设施类型（docs/spec/facility-plugin.md §5）。
 *
 * <p>每个类型固定 effectType 与 magnitudeUnit 白名单；{@code extinguisher} 是 V0.3c 引入的
 * {@code hydrant} 兼容别名（语义、单位完全一致），保留以免旧场景配置失效。
 */
public enum FacilityType {

    /** 消防栓：extinguish / kW（FR-13）。 */
    HYDRANT("hydrant", "extinguish", "kW"),
    /** 窗户逃生/破拆点：escape / m（FR-14）。 */
    WINDOW("window", "escape", "m"),
    /** 救援队：guide / person_per_s（FR-15 契约位）。 */
    RESCUE("rescue", "guide", "person_per_s"),
    /** 预设关闭出口：不产生 FacilityEffect，到 activationTime 关闭所在出口（FR-14 反向用例）。 */
    EXIT_BLOCKER("exit-blocker", "close", null);

    private final String configName;
    private final String effectType;
    private final String expectedUnit;

    FacilityType(String configName, String effectType, String expectedUnit) {
        this.configName = configName;
        this.effectType = effectType;
        this.expectedUnit = expectedUnit;
    }

    public String configName() {
        return configName;
    }

    public String effectType() {
        return effectType;
    }

    /** 该类型允许的 magnitudeUnit；null 表示不使用效果单位（exit-blocker）。 */
    public String expectedUnit() {
        return expectedUnit;
    }

    /** 配置字符串 → 类型；未知返回 null（调用方按 CFG-001 拒绝）。 */
    public static FacilityType of(String raw) {
        if (raw == null) {
            return null;
        }
        if ("extinguisher".equals(raw)) {
            return HYDRANT;
        }
        for (FacilityType t : values()) {
            if (t.configName.equals(raw)) {
                return t;
            }
        }
        return null;
    }
}
