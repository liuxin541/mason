package com.masonfire.fire;

import com.masonfire.config.ConfigException;
import com.masonfire.config.ScenarioConfig;
import com.masonfire.grid.Grid2D;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 烟气构件注册表（构件化 V1.1，对应 PRD-PROD §6.1）。
 *
 * <p>{@code $.smoke.model} 即构件 id：默认 {@code simplified-v1}，{@code none} 表示关闭烟气。
 * 未知 id 返回 {@code MOD-001}，版本不兼容返回 {@code MOD-002}。
 */
public final class SmokeModelRegistry {

    public static final String API_VERSION = "1.0";
    public static final String DEFAULT_ID = DefaultSmokeModel.ID;

    /** 烟气构件工厂：需要先有火场才能建源项。 */
    public interface Factory {
        SmokeModel create(Grid2D grid, ScenarioConfig cfg, FireModel fire);
    }

    /** 构件元信息：工厂 + 版本 + 依赖能力（供 {@code /components} 展示，无需实例化）。 */
    public static final class Entry {
        public final Factory factory;
        public final String version;
        public final List<String> requires;

        Entry(Factory factory, String version, List<String> requires) {
            this.factory = factory;
            this.version = version;
            this.requires = Collections.unmodifiableList(new ArrayList<String>(requires));
        }
    }

    private static final Map<String, Entry> REG = new LinkedHashMap<String, Entry>();

    static {
        REG.put(DEFAULT_ID, new Entry(DefaultSmokeModel::new, DefaultSmokeModel.VERSION,
                Collections.singletonList("fire")));
        // none 构件：同一实现 + 强制不演算，保证浓度恒 0 且不消费火场
        REG.put(SmokeModel.NONE_ID, new Entry(new Factory() {
            @Override
            public SmokeModel create(Grid2D grid, ScenarioConfig cfg, FireModel fire) {
                return new DefaultSmokeModel(grid, cfg, fire, false);
            }
        }, DefaultSmokeModel.VERSION, Collections.singletonList("fire")));
    }

    private SmokeModelRegistry() {
    }

    public static void register(String id, String version, List<String> requires, Factory factory) {
        if (id == null || id.isEmpty()) {
            throw new IllegalArgumentException("smoke model id must not be empty");
        }
        REG.put(id, new Entry(factory, version == null ? "0.0" : version,
                requires == null ? Collections.<String>singletonList("fire") : requires));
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

    public static List<String> requiresOf(String id) {
        Entry e = REG.get(id);
        return e == null ? Collections.<String>emptyList() : e.requires;
    }

    /** 按配置装配：{@code $.smoke.model} 为空时用默认构件。 */
    public static SmokeModel load(Grid2D grid, ScenarioConfig cfg, FireModel fire) throws ConfigException {
        String id = (cfg.smoke == null || cfg.smoke.model == null || cfg.smoke.model.isEmpty())
                ? DEFAULT_ID : cfg.smoke.model;
        String requiredVersion = cfg.smoke == null ? null : cfg.smoke.modelVersion;
        return load(id, requiredVersion, grid, cfg, fire);
    }

    /**
     * 指定 id 装配。
     *
     * @throws ConfigException MOD-001 构件不存在；MOD-002 版本不兼容
     */
    public static SmokeModel load(String id, String requiredVersion, Grid2D grid,
                                  ScenarioConfig cfg, FireModel fire) throws ConfigException {
        Entry entry = REG.get(id);
        if (entry == null) {
            throw new ConfigException("MOD-001", "$.smoke.model", "smoke model not found: " + id);
        }
        SmokeModel model = entry.factory.create(grid, cfg, fire);
        if (requiredVersion != null && !requiredVersion.isEmpty() && !requiredVersion.equals(model.version())) {
            throw new ConfigException("MOD-002", "$.smoke.modelVersion",
                    "smoke model " + id + " version " + model.version()
                            + " incompatible with required " + requiredVersion);
        }
        return model;
    }
}
