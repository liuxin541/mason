package com.masonfire.env;

import com.masonfire.config.ConfigException;

import java.util.Collections;
import java.util.List;

/**
 * 环境构件接口（阶段 2，构件化 V1.2）。
 *
 * <p>与 {@code FireModel} / {@code SmokeModel} 同构：显式注册、按 id 装配、元信息供 /components 展示。
 * 三个内置实现分别是 IFC 子集几何、Python 体素、Java 程序化格子楼体，互为<b>可替换的视图后端</b>，
 * 而不是三种互相竞争的仿真环境——它们都只产出 {@link EnvironmentSpec} 这份只读契约，
 * <b>不写回 Grid2D / FireModel / SmokeModel</b>（ifc-subset-v1 §7 硬边界）。
 *
 * <p>为什么值得有 Java 程序化后端：BIM glb 是 3.9MB 黑盒二进制，拓扑与几何无法 diff、无法单测；
 * 程序化后端一次生成拓扑 + 几何，可哈希、可复现、可在无 BIM 资产时降级，正好补上 BIM 的短板。
 */
public interface EnvironmentProvider {

    /** 能力标识，供 {@code ComponentWiring} 依赖校验与 /components 展示。 */
    String CAPABILITY = "environment";

    /** 稳定构件 id，写入 /components.current 与 configHash 的 components: 段。 */
    String id();

    String version();

    default String capability() {
        return CAPABILITY;
    }

    /** 依赖的能力；内置三个环境构件都不依赖烟火/智能体。 */
    default List<String> requires() {
        return Collections.emptyList();
    }

    /**
     * 生成 environment-v1 契约。实现不得修改仿真状态；失败时抛 {@link ConfigException}，
     * 由 {@code /reconfigure} 事务回滚到旧契约。
     */
    EnvironmentSpec describe(EnvironmentInput in) throws ConfigException;

    /**
     * 归一化到 {@code in.nx() x in.ny()} 仿真网格的可通行 cell 索引（升序、去重）。
     * 用于阶段 4 的跨后端漂移 diff：不同分辨率的后端按 {@link EnvironmentSpec} 的 scale 段映射后比较。
     */
    int[] passableCells(EnvironmentInput in);
}
