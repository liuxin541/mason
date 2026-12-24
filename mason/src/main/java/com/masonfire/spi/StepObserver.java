package com.masonfire.spi;

import com.masonfire.core.SimContext;

/**
 * 每步结束后的只读观察者（V1.3：遥测 / LLM 能力层的局面采样点）。
 *
 * <p>内核（{@code core.SimEngine}）只依赖这个中性接口，不知道观察者是遥测、回放还是 LLM 分析层；
 * 实现由应用层（Web 服务 / 命令行实验）在启动前注入到 {@link SimContext#stepObserver}，默认空实现，
 * 因此不注入时仿真行为与输出逐位不变。
 *
 * <p>约定：在步进线程上同步调用，**必须非阻塞（毫秒级拷贝）且不得修改 {@code ctx} 或任何模型状态**；
 * 内核会隔离实现抛出的 {@link RuntimeException}，不影响仿真。
 */
public interface StepObserver {

    /** 每步 §6.2.7 第 8 步与终止判定之后调用。 */
    void onStep(SimContext ctx);

    /** 空实现（默认）：什么都不做。 */
    StepObserver NOOP = new StepObserver() {
        @Override
        public void onStep(SimContext ctx) {
        }
    };
}