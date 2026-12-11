package com.masonfire.spi;

/**
 * 火灾分区变化事件（AC-06-10 的 {@code fire_block_changed}）。
 *
 * <p>V1.2 起从 {@code fire.FireModel} 的内嵌类型提升为独立中立类型：原先内核与领域各自
 * 声明一份同名内嵌类，{@code List<FireBlockChange>} 的泛型实参不同，导致
 * {@code fire.FireModel} 无法继承 SPI 契约（返回类型不兼容）。提升为单一类型后，
 * 事件流只有一种形态。
 */
public final class FireBlockChange {

    public final int cellIndex;
    public final boolean blocked;

    public FireBlockChange(int cellIndex, boolean blocked) {
        this.cellIndex = cellIndex;
        this.blocked = blocked;
    }

    @Override
    public String toString() {
        return "FireBlockChange{cell=" + cellIndex + ", blocked=" + blocked + "}";
    }
}
