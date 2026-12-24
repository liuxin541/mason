package com.masonfire.spi;

import com.masonfire.config.ScenarioConfig;
import com.masonfire.core.SimContext;

/**
 * 设施子系统装配工厂（V1.2）：应用层把具体实现（{@code facility.FacilityRegistry::new}）
 * 交给内核，内核在 {@code SimEngine.init()} 期才创建实例——与旧行为一致（每次 init 新建注册表，
 * 且创建时机在智能体模块 init 之后，保证插件 init 与 {@code facility_failed} 事件时序不变）。
 */
public interface FacilitySystemFactory {

    FacilitySystem create(ScenarioConfig cfg, SimContext sim);
}