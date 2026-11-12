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
