package com.masonfire.bim;

/** IFCBUILDINGSTOREY（B2）。标高与索引均为米 / 按标高升序的 0-based 序号。 */
public final class Storey {

    public final long entityId;
    public final String name;
    public final double elevationM;
    public final long placementRef;
    public final int index;

    public Storey(long entityId, String name, double elevationM, long placementRef, int index) {
        this.entityId = entityId;
        this.name = name;
        this.elevationM = elevationM;
        this.placementRef = placementRef;
        this.index = index;
    }

    @Override
    public String toString() {
        return name + "(z=" + elevationM + "m, idx=" + index + ")";
    }
}
