package com.masonfire.env;

import com.masonfire.config.ConfigException;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * 环境构件注册表（阶段 2，构件化 V1.2）。
 *
 * <p>与 {@code FireModelRegistry} / {@code SmokeModelRegistry} 完全同构：显式注册、
 * 按 {@code components.env} 装配、{@code /components} 暴露清单。不用 ServiceLoader 的原因同前
 * （本工程把 src/main/java 同时作为 resources 拷贝，META-INF/services 扫描在 IDE 与 mvn 间易漏）。
 *
 * <p>错误码沿用构件体系：MOD-001 未知构件、MOD-002 版本不兼容、MOD-003 依赖缺失；
 * 环境构件自身的构造失败用 ENV-001（/reconfigure 会据此回滚，旧契约继续可用）。
 */
public final class EnvironmentRegistry {

    public static final String API_VERSION = "1.0";
    public static final String DEFAULT_ID = IfcSubsetEnvironmentProvider.ID;
    /** 旧 MASON 引擎没有 IFC 几何，默认吃 Python 体素。 */
    public static final String LEGACY_DEFAULT_ID = VoxelEnvironmentProvider.ID;

    public static final class Entry {
        public final Supplier<EnvironmentProvider> factory;
        public final String version;
        public final String description;
        public final List<String> requires;

        Entry(Supplier<EnvironmentProvider> factory, String version, String description, List<String> requires) {
            this.factory = factory;
            this.version = version;
            this.description = description;
            this.requires = Collections.unmodifiableList(new ArrayList<String>(requires));
        }
    }

    private static final Map<String, Entry> REG = new LinkedHashMap<String, Entry>();

    static {
        register(IfcSubsetEnvironmentProvider.ID, IfcSubsetEnvironmentProvider.VERSION,
                "IFC 子集几何（真实建筑 solids，无几何时降级）",
                Collections.<String>emptyList(), IfcSubsetEnvironmentProvider::new);
        register(VoxelEnvironmentProvider.ID, VoxelEnvironmentProvider.VERSION,
                "Python BIM 体素（3D 脚层切片，0.25m）",
                Collections.<String>emptyList(), VoxelEnvironmentProvider::new);
        register(ProceduralEnvironmentProvider.ID, ProceduralEnvironmentProvider.VERSION,
                "Java 程序化格子楼体（无 BIM 资产可运行，可复现）",
                Collections.<String>emptyList(), ProceduralEnvironmentProvider::new);
    }

    private EnvironmentRegistry() {
    }

    public static void register(String id, String version, String description,
                                List<String> requires, Supplier<EnvironmentProvider> factory) {
        if (id == null || id.isEmpty()) {
            throw new IllegalArgumentException("environment provider id must not be empty");
        }
        REG.put(id, new Entry(factory, version == null ? "0.0" : version,
                description == null ? "" : description,
                requires == null ? Collections.<String>emptyList() : requires));
    }

    /** 注销自定义构件（实验性构件用完即撤，避免污染 /components 清单）。内置构件也可被移除，调用方自负。 */
    public static void unregister(String id) {
        REG.remove(id);
    }

    public static List<String> ids() {
        return new ArrayList<String>(REG.keySet());
    }

    public static boolean isKnown(String id) {
        return id != null && REG.containsKey(id);
    }

    public static String versionOf(String id) {
        Entry e = REG.get(id);
        return e == null ? null : e.version;
    }

    public static String descriptionOf(String id) {
        Entry e = REG.get(id);
        return e == null ? "" : e.description;
    }

    public static List<String> requiresOf(String id) {
        Entry e = REG.get(id);
        return e == null ? Arrays.<String>asList() : e.requires;
    }

    /**
     * 新引擎按输入自动选默认构件：有 IFC 几何用 ifc-subset，否则用程序化格子楼体。
     * 不因为磁盘上恰好有体素文件就默认吃 0.25 分辨率的旧管线；体素构件由面板显式选择。
     * 旧 MASON 引擎走 {@link #LEGACY_DEFAULT_ID}。
     */
    public static String defaultIdFor(EnvironmentInput in) {
        if (in != null && in.geometry != null && in.geometry.has3D()) {
            return IfcSubsetEnvironmentProvider.ID;
        }
        return ProceduralEnvironmentProvider.ID;
    }

    /** 装配构件实例；未知 id 抛 MOD-001。 */
    public static EnvironmentProvider load(String id) throws ConfigException {
        Entry e = REG.get(id);
        if (e == null) {
            throw new ConfigException("MOD-001", "components.env", "environment provider not found: " + id);
        }
        return e.factory.get();
    }

    /**
     * 一步装配 + 生成契约，供 HTTP 端点与 CI 门禁调用。
     * 非 ConfigException 的运行时异常统一包成 ENV-001，保证 /reconfigure 能事务回滚。
     */
    public static EnvironmentSpec describe(String id, EnvironmentInput in) throws ConfigException {
        EnvironmentProvider p = load(id);
        try {
            EnvironmentSpec s = p.describe(in);
            if (s == null) {
                throw new IllegalStateException("provider " + id + " returned null spec");
            }
            // 构件标识由注册表统一盖章，任何调用方（HTTP / CLI / CI）拿到的契约都自描述。
            s.componentId = p.id();
            s.componentVersion = p.version();
            return s;
        } catch (ConfigException ce) {
            throw ce;
        } catch (RuntimeException e) {
            throw new ConfigException("ENV-001", "components.env",
                    "environment provider " + id + " failed: " + e.getMessage());
        }
    }

    /** 生成用于阶段 4 漂移门禁的可通行集合。 */
    public static int[] passableCells(String id, EnvironmentInput in) throws ConfigException {
        return load(id).passableCells(in);
    }
}
