package com.masonfire.bim;

/**
 * IFC 长度单位上下文（B2）。
 *
 * <p>IFC 模型中的所有长度数值（坐标、宽高、标高、拉伸深度）都以「模型单位」存储，
 * 乘以 {@link #metersPerUnit()} 得到米。系数由
 * {@code IFCPROJECT → IFCUNITASSIGNMENT → 首个 .LENGTHUNIT.} 推导，
 * 推导不出时 {@link IfcSubsetImporter} 抛 BIM-002，绝不猜测换算。
 */
public final class UnitContext {

    private final double metersPerUnit;
    private final long sourceEntityId;
    private final String description;

    public UnitContext(double metersPerUnit, long sourceEntityId, String description) {
        if (!Double.isFinite(metersPerUnit) || metersPerUnit <= 0.0) {
            throw new IllegalArgumentException("metersPerUnit must be finite and > 0");
        }
        this.metersPerUnit = metersPerUnit;
        this.sourceEntityId = sourceEntityId;
        this.description = description;
    }

    public double metersPerUnit() {
        return metersPerUnit;
    }

    public double toMeters(double value) {
        return value * metersPerUnit;
    }

    public long sourceEntityId() {
        return sourceEntityId;
    }

    public String description() {
        return description;
    }

    @Override
    public String toString() {
        return "UnitContext{" + description + ", m/unit=" + metersPerUnit
                + ", source=#" + sourceEntityId + '}';
    }
}
