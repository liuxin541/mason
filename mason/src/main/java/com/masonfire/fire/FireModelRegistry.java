package com.masonfire.fire;

import com.masonfire.config.ConfigException;
import com.masonfire.config.ScenarioConfig;
import com.masonfire.grid.Grid2D;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;

/**
 * 火焰构件注册表（构件化 V1.1，对应 PRD-PROD §6.1）。
 *
 * <p>与 {@code AgentModuleRegistry} 同构：显式 {@link #register} 注册，{@link #load} 按
 * {@code $.fire.modelId} 装配。未知 id 返回 {@code MOD-001}，版本不兼容返回 {@code MOD-002}。
 *
 * <p>为什么不用 {@code ServiceLoader}：本工程把 {@code src/main/java} 同时作为 {@code <resources>}
 * 拷贝，且 IDE 与 {@code mvn} 的运行期 classpath 不一致，{@code META-INF/services} 扫描易漏。
 * 显式注册表 + {@code /components} 暴露清单，对外表现为"自动发现"，内部零扫描。
 */
public final class FireModelRegistry {

    public static final String API_VERSION = "1.0";
    public static final String DEFAULT_ID = DefaultFireModel.ID;

    /** 构件元信息：工厂 + 版本 + 依赖能力（供 {@code /components} 展示，无需实例化）。 */
    public static final class Entry {
        public final BiFunction<Grid2D, ScenarioConfig, FireModel> factory;
        public final String version;
        public final List<String> requires;

        Entry(BiFunction<Grid2D, ScenarioConfig, FireModel> factory, String version, List<String> requires) {
            this.factory = factory;
            this.version = version;
            this.requires = Collections.unmodifiableList(new ArrayList<String>(requires));
        }
    }

    private static final Map<String, Entry> REG = new LinkedHashMap<String, Entry>();

    static {
        REG.put(DEFAULT_ID, new Entry(DefaultFireModel::new, DefaultFireModel.VERSION,
                Collections.<String>emptyList()));
    }

    private FireModelRegistry() {
    }

    /** 注册自定义火焰构件（同 id 覆盖，便于实验替换）。 */
    public static void register(String id, String version, List<String> requires,
                                BiFunction<Grid2D, ScenarioConfig, FireModel> factory) {
        if (id == null || id.isEmpty()) {
            throw new IllegalArgumentException("fire model id must not be empty");
        }
        REG.put(id, new Entry(factory, version == null ? "0.0" : version,
                requires == null ? Collections.<String>emptyList() : requires));
    }

    /** 已注册的构件 id 清单。 */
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

    public static List<String> requiresOf(String id) {
        Entry e = REG.get(id);
        return e == null ? Arrays.<String>asList() : e.requires;
    }

    /** 按配置装配：{@code $.fire.modelId} 为空时用默认构件。 */
    public static FireModel load(Grid2D grid, ScenarioConfig cfg) throws ConfigException {
        String id = (cfg.fire == null || cfg.fire.modelId == null || cfg.fire.modelId.isEmpty())
                ? DEFAULT_ID : cfg.fire.modelId;
        String requiredVersion = cfg.fire == null ? null : cfg.fire.modelVersion;
        return load(id, requiredVersion, grid, cfg);
    }

    /**
     * 指定 id 装配。
     *
     * @throws ConfigException MOD-001 构件不存在；MOD-002 版本不兼容
     */
    public static FireModel load(String id, String requiredVersion, Grid2D grid, ScenarioConfig cfg)
            throws ConfigException {
        Entry entry = REG.get(id);
        if (entry == null) {
            throw new ConfigException("MOD-001", "$.fire.modelId", "fire model not found: " + id);
        }
        FireModel model = entry.factory.apply(grid, cfg);
        if (requiredVersion != null && !requiredVersion.isEmpty() && !requiredVersion.equals(model.version())) {
            throw new ConfigException("MOD-002", "$.fire.modelVersion",
                    "fire model " + id + " version " + model.version()
                            + " incompatible with required " + requiredVersion);
        }
        return model;
    }
}
