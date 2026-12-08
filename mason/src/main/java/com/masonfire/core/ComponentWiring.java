package com.masonfire.core;

import com.masonfire.config.ConfigException;
import com.masonfire.config.ScenarioConfig;
import com.masonfire.fire.FireModel;
import com.masonfire.fire.FireModelRegistry;
import com.masonfire.fire.SmokeModel;
import com.masonfire.fire.SmokeModelRegistry;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 构件依赖校验（构件化 V1.1，错误码 {@code MOD-003}）。
 *
 * <p>构件只声明"我需要什么能力"（{@link FireModel#requires()} / {@link SmokeModel#requires()} 与
 * 注册表元信息），由内核校验"所选构件集合是否提供了这些能力"。缺依赖时**必须启动期失败**：
 * 若放任运行，仿真会安静地产出一份看起来正常但物理上错误的结果，比崩溃更难发现。
 *
 * <p>当前三个内置构件（{@code simplified-fire-v1} / {@code simplified-v1} / {@code none}）
 * 的依赖都能被满足（火场恒存在），校验恒通过；该机制是为后续"需要风向/需要燃料图"的构件预留。
 */
public final class ComponentWiring {

    /** 能力标识：火场。 */
    public static final String CAP_FIRE = "fire";
    /** 能力标识：烟气场。 */
    public static final String CAP_SMOKE = "smoke";

    private ComponentWiring() {
    }

    /** 配置中选择的火焰构件 id（空则默认）。 */
    public static String selectedFireId(ScenarioConfig cfg) {
        return (cfg.fire == null || cfg.fire.modelId == null || cfg.fire.modelId.isEmpty())
                ? FireModelRegistry.DEFAULT_ID : cfg.fire.modelId;
    }

    /** 配置中选择的烟气构件 id（空则默认）。 */
    public static String selectedSmokeId(ScenarioConfig cfg) {
        return (cfg.smoke == null || cfg.smoke.model == null || cfg.smoke.model.isEmpty())
                ? SmokeModelRegistry.DEFAULT_ID : cfg.smoke.model;
    }

    /**
     * 校验所选烟火构件的能力闭包。
     *
     * <p>依赖声明有两个来源：构件实例的 {@code requires()}（运行期真实消费）与注册表元信息
     * （面板展示、选择期校验）。两者可能漂移，这里取 <b>并集</b>——任一来源声明了依赖就要求满足，
     * 避免"元信息写了 wind、实现忘了 override"导致校验被绕过。
     *
     * <p>注意以 <b>配置里的选择 id</b> 而非 {@code model.id()} 去查元信息：{@code none} 这类
     * 别名构件的实例 id 会折叠成 {@code none}，用实例 id 查会查错条目。
     *
     * @throws ConfigException MOD-003 依赖缺失
     */
    public static void validate(ScenarioConfig cfg, FireModel fire, SmokeModel smoke) throws ConfigException {
        Set<String> provided = new LinkedHashSet<String>();
        provided.add(fire.capability());
        provided.add(smoke.capability());
        String fireId = selectedFireId(cfg);
        String smokeId = selectedSmokeId(cfg);
        checkRequired("$.fire.modelId", "fire", fireId,
                union(fire.requires(), FireModelRegistry.requiresOf(fireId)), provided);
        checkRequired("$.smoke.model", "smoke", smokeId,
                union(smoke.requires(), SmokeModelRegistry.requiresOf(smokeId)), provided);
    }

    /** 合并声明来源（顺序稳定，便于报错信息可复现）。 */
    private static List<String> union(List<String> fromInstance, List<String> fromRegistry) {
        Set<String> merged = new LinkedHashSet<String>();
        if (fromInstance != null) {
            merged.addAll(fromInstance);
        }
        if (fromRegistry != null) {
            merged.addAll(fromRegistry);
        }
        return new ArrayList<String>(merged);
    }

    private static void checkRequired(String path, String role, String id,
                                      List<String> requires, Set<String> provided) throws ConfigException {
        if (requires == null) {
            return;
        }
        for (String need : requires) {
            if (!provided.contains(need)) {
                throw new ConfigException("MOD-003", path,
                        role + " component " + id + " requires capability '" + need
                                + "' but no selected component provides it");
            }
        }
    }

    /** 诊断用：返回当前所选构件提供的能力清单。 */
    public static Set<String> capabilities(FireModel fire, SmokeModel smoke) {
        Set<String> provided = new LinkedHashSet<String>();
        provided.add(fire.capability());
        provided.add(smoke.capability());
        return provided;
    }
}
