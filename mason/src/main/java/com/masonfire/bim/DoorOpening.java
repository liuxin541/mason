package com.masonfire.bim;

/** 门 / 开口（B2）：世界米坐标 + 宽高。B3 用它导出出口候选与可通行 DOOR cell。 */
public final class DoorOpening {

    public final long entityId;
    public final String storey;
    public final double x;
    public final double y;
    public final double z;
    public final double widthM;
    public final double heightM;

    public DoorOpening(long entityId, String storey,
                       double x, double y, double z, double widthM, double heightM) {
        this.entityId = entityId;
        this.storey = storey;
        this.x = x;
        this.y = y;
        this.z = z;
        this.widthM = widthM;
        this.heightM = heightM;
    }
}
