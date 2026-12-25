package com.masonfire.app;

import com.masonfire.agent.AgentModule;
import com.masonfire.agent.AgentModuleRegistry;
import com.masonfire.bim.BuildingGeometry;
import com.masonfire.config.ConfigException;
import com.masonfire.config.ScenarioConfig;
import com.masonfire.core.SimContext;
import com.masonfire.facility.FacilityRegistry;
import com.masonfire.fire.ComponentWiring;
import com.masonfire.fire.FireModel;
import com.masonfire.fire.FireModelRegistry;
import com.masonfire.fire.SmokeModel;
import com.masonfire.fire.SmokeModelRegistry;
import com.masonfire.grid.Grid2D;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Collections;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * 应用层装配器（V1.2）：把「读配置 → 选构件实现 → 造实例」集中到一处。
 *
 * <p>为什么需要它：此前 {@code core.SimContext} 在构造期直接调
 * {@code FireModelRegistry.load()} / {@code SmokeModelRegistry.load()} /
 * {@code AgentModuleRegistry.load()}，内核因此必须 import 领域包。只要装配决策留在内核，
 * 无论接口搬到哪个中立包，内核都会反向依赖领域——这是 V1.2 第 2 次尝试失败的真实原因
 * （见 {@code docs/internal/next-steps.md} §60.6）。
 *
 * <p>分层约定：本类属于应用层，允许同时依赖内核与全部领域包；内核不得反过来依赖本类。
 * 调用方统一走 {@link #create} 三个重载，参数与旧版 {@code SimContext} 构造器完全一致，
 * 因此迁移是纯机械替换。
 */
public final class Bootstrap {

    private Bootstrap() {
    }

    /** 默认日志目录 {@code logs/}，无构件选项。 */
    public static SimContext create(ScenarioConfig cfg, Path outRoot, String runTag) throws Exception {
        return create(cfg, outRoot, runTag, Paths.get("logs"), Collections.<String, String>emptyMap());
    }

    /** 指定日志目录（测试常用临时目录）。 */
    public static SimContext create(ScenarioConfig cfg, Path outRoot, String runTag, Path logDir)
            throws Exception {
        return create(cfg, outRoot, runTag, logDir, Collections.<String, String>emptyMap());
    }

    /**
     * 全参装配。
     *
     * <p>顺序有意义：先定网格（BIM 分支用 {@code PlanExtractor} 推导的 2D 网格，
     * json-geometry-v1 走内联矩形），再按网格与配置选火/烟实现，最后做依赖闭包校验。
     * 校验必须在几何与燃料都就位后、任何运行期推进之前完成，缺失即启动失败（MOD-003）。
     */
    public static SimContext create(ScenarioConfig cfg, Path outRoot, String runTag, Path logDir,
                                    Map<String, String> agentOpts) throws Exception {
        final boolean bim = "ifc-subset-v1".equals(cfg.building.bimFormat) && cfg.bimPlan != null;
        Grid2D grid;
        BuildingGeometry geometry;
        if (bim) {
            grid = cfg.bimPlan.grid;
            geometry = cfg.bimPlan.geometry;
        } else if (cfg.geometryPlan != null) {
            // V3-8：Blender 模型驱动的 2D 网格（blender-plan-v1），墙体/房间/门位直接来自 GLB
            grid = Grid2D.fromObstacleRows(cfg.geometryPlan.nx, cfg.geometryPlan.ny, cfg.geometryPlan.obstacles);
            geometry = cfg.geometry;
        } else {
            grid = Grid2D.rectangle(cfg.grid.nx, cfg.grid.ny);
            geometry = cfg.geometry;
        }
        for (ScenarioConfig.Exit e : cfg.exits) {
            if (e.enabled && e.cells != null && !e.cells.isEmpty()) {
                grid.markExitCells(e.exitId, e.cells);
            }
        }
        String badExit = grid.firstInvalidExit();
        if (badExit != null) {
            throw new ConfigException("CFG-013", "$.exits[].cells",
                    "exit " + badExit + " has no adjacent passable cell");
        }

        // V0.2 FR-07：加载智能体模块（缺省 mock）。失败（MOD-001/002）向上抛出，由调用方记录。
        AgentModule agentModule = AgentModuleRegistry.load(
                cfg.agents == null ? null : cfg.agents.moduleId,
                cfg.agents == null ? null : cfg.agents.moduleVersion);

        FireModel fire = FireModelRegistry.load(grid, cfg);
        if (bim) {
            // 显式对齐 FR-02 燃料覆盖：可燃 cell 集合之外清零（V1.0 口径 = 全部静态可通行 cell）。
            Set<Integer> fuel = new HashSet<Integer>();
            for (int idx : cfg.bimPlan.fuelCellIndices) {
                fuel.add(idx);
            }
            for (int i = 0; i < grid.size(); i++) {
                if (!fuel.contains(i)) {
                    fire.setFuelLoad(grid.ix(i), grid.iy(i), 0.0f);
                }
            }
        }
        SmokeModel smoke = SmokeModelRegistry.load(grid, cfg, fire);
        // 构件化 V1.1：依赖闭包校验（MOD-003）。缺失即启动失败，避免静默产出错误结果。
        ComponentWiring.validate(cfg, fire, smoke);

        // V1.2：设施子系统也在这里定实现（内核只认 spi.FacilitySystemFactory），
        // 但实例由 SimEngine.init() 经工厂创建，保持「每次 init 新建注册表」与事件时序不变。
        return new SimContext(cfg, outRoot, runTag, logDir, agentOpts,
                grid, geometry, fire, smoke, agentModule, FacilityRegistry::new);
    }
}
