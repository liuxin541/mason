package com.masonfire.agent;

import com.masonfire.config.ConfigException;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;

/**
 * AgentModule 注册表。默认注册 {@code "mock"}（无行为占位模块）。
 *
 * <p>真实行为模型（V0.2）通过 {@link #register} 注册；加载未知 id 返回 MOD-001，
 * 版本不兼容返回 MOD-002。
 */
public final class AgentModuleRegistry {

    public static final String API_VERSION = "0.1";
    public static final String DEFAULT_ID = "mock";

    private static final Map<String, Supplier<AgentModule>> REG =
            new LinkedHashMap<String, Supplier<AgentModule>>();

    static {
        REG.put(DEFAULT_ID, MockAgentModule::new);
        REG.put(DefaultAgentModule.ID, DefaultAgentModule::new);
        REG.put(CoordinatedAgentModule.ID, CoordinatedAgentModule::new);
        REG.put(PerceptionAgentModule.ID, PerceptionAgentModule::new);
    }

    private AgentModuleRegistry() {
    }

    /** 注册自定义模块（真实行为模型 / 测试用模块）。 */
    public static void register(String id, Supplier<AgentModule> factory) {
        if (id == null || id.isEmpty()) {
            throw new IllegalArgumentException("module id must not be empty");
        }
        REG.put(id, factory);
    }

    /** 已注册模块 id 清单（供 {@code /components} 展示）。 */
    public static java.util.List<String> ids() {
        return new java.util.ArrayList<String>(REG.keySet());
    }

    /** 模块版本；未注册返回 null。实例化无副作用（模块构造不含 IO）。 */
    public static String versionOf(String id) {
        Supplier<AgentModule> factory = REG.get(id);
        if (factory == null) {
            return null;
        }
        try {
            return factory.get().version();
        } catch (RuntimeException e) {
            return "?";
        }
    }

    /**
     * 模块自述的可调参数清单；未注册或实例化失败返回空表。
     *
     * <p>{@code /components} 用它替代此前硬编码的 {@code addAgentOpt(...)} 四行，
     * 使"模块新增参数"只需要改模块一侧，前端零改动。
     */
    public static java.util.List<AgentOptionSpec> optionSpecsOf(String id) {
        Supplier<AgentModule> factory = REG.get(id);
        if (factory == null) {
            return java.util.Collections.emptyList();
        }
        try {
            java.util.List<AgentOptionSpec> specs = factory.get().optionSpecs();
            return specs == null ? java.util.Collections.emptyList() : specs;
        } catch (RuntimeException e) {
            return java.util.Collections.emptyList();
        }
    }

    /** 已知参数键 → 规格，供 {@code /reconfigure} 校验；未声明的键不在表内。 */
    public static java.util.Map<String, AgentOptionSpec> optionSpecIndex(String id) {
        java.util.Map<String, AgentOptionSpec> idx = new LinkedHashMap<String, AgentOptionSpec>();
        for (AgentOptionSpec s : optionSpecsOf(id)) {
            idx.put(s.key(), s);
        }
        return idx;
    }

    /**
     * 按 id 加载模块；id 为空或 null 时回退默认 mock。
     *
     * @throws ConfigException MOD-001 模块不存在；MOD-002 版本不兼容
     */
    public static AgentModule load(String moduleId, String requiredVersion) throws ConfigException {
        String id = (moduleId == null || moduleId.isEmpty()) ? DEFAULT_ID : moduleId;
        Supplier<AgentModule> factory = REG.get(id);
        if (factory == null) {
            throw new ConfigException("MOD-001", "$.agents.moduleId", "agent module not found: " + id);
        }
        AgentModule module = factory.get();
        if (requiredVersion != null && !requiredVersion.isEmpty() && !requiredVersion.equals(module.version())) {
            throw new ConfigException("MOD-002", "$.agents.moduleVersion",
                    "module " + id + " version " + module.version() + " incompatible with required " + requiredVersion);
        }
        return module;
    }
}
