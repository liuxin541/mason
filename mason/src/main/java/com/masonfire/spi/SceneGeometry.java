package com.masonfire.spi;

/**
 * 场景几何的中立视图（V1.2 内核解耦）。
 *
 * <p>为什么不直接让内核持有具体的 {@code bim.BuildingGeometry}：内核只需要「把场景几何
 * 原样交给可视化消费」，不关心 IFC 的楼层、门、楼板语义。用一个空标记接口把契约降为
 * 「有个几何对象」这一件事，具体类型由应用层在消费点（如 {@code /bimGeometry}）向下转型。
 *
 * <p>本接口刻意不含任何成员：内核读不到几何内容就说明它没有越界去解释 BIM 领域数据。
 * 若将来内核真要读几何，须在此声明具体访问器并同步 PRD 的 V1.2 契约。
 */
public interface SceneGeometry {
}