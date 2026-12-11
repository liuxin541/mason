package com.masonfire.fire;

/**
 * 火灾模型契约（领域侧别名）。
 *
 * <p>V1.2 起本接口<b>不再声明任何成员</b>：方法、常量 {@code FUEL_SOURCE_ID} 与
 * {@code FireBlockChange} 事件类型全部继承自中立契约 {@link com.masonfire.spi.FireModel}。
 *
 * <p>为什么必须这样做：内核 {@code core} 需要持有"火"这个能力，但不应认识
 * {@code com.masonfire.fire} 包。若内外各留一份同名声明，{@code step()} 返回的
 * {@code List<FireBlockChange>} 泛型实参不同，两个接口的方法会因返回类型不兼容而冲突。
 * 因此领域侧只保留一个空别名，实现类（{@link DefaultFireModel}）直接对齐 SPI 签名。
 *
 * <p>领域特有的东西（注册表 {@link FireModelRegistry}、元信息校验的 {@code requiresOf}）
 * 仍留在本包：它们属于装配期职责，不属于运行期契约。
 *
 * @see com.masonfire.spi.FireModel
 */
public interface FireModel extends com.masonfire.spi.FireModel {
}
