package com.masonfire.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.masonfire.agent.AgentMetrics;
import com.masonfire.agent.AgentModule;
import com.masonfire.agent.AgentModuleConfig;
import com.masonfire.agent.AgentOutput;
import com.masonfire.agent.ExitFlowModel;
import com.masonfire.agent.FlowFieldRecomputeTrigger;
import com.masonfire.agent.FlowFieldSet;
import com.masonfire.analysis.MetricsCollector;
import com.masonfire.config.ConfigException;
import com.masonfire.config.SimException;
import com.masonfire.facility.FacilityContext;
import com.masonfire.facility.FacilityRegistry;
import com.masonfire.facility.WindowPlugin;
import com.masonfire.fire.DivergenceGuard;
import com.masonfire.fire.FireModel;
import com.masonfire.output.FrameRenderer;
import com.masonfire.output.OutputException;
import com.masonfire.output.RunManifest;

import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * PRD-PROD v2.6 §6.2.7 每步执行顺序（硬编码，不可配置）：
 *
 * <pre>
 * 1 火焰更新  2 烟气更新  3 设施更新  4 Agent 感知  5 Agent 决策
 * 6 Agent 移动  7 指标采集  8 流场周期重算判断
 * </pre>
 *
 * <p>V0.2 Phase 1：第 4~6 步统一委托给 {@link AgentModule}（当前默认 mock，无 Agent 时为 no-op）。
 * 模块由 {@link com.masonfire.agent.AgentModuleRegistry} 在 SimContext 构造期加载；
 * 步进异常由内核隔离为 SIM-002，不导致崩溃（FR-07 规则 3）。
 * V0.2 Phase 2：第 8 步按 §6.2.2 L1 触发条件重算全局流场（{@link FlowFieldSet}）。
 * V0.3：第 3 步由 {@link FacilityRegistry} 驱动设施插件（FR-13 消防栓 / FR-14 窗户与动态出口 /
 * FR-16 设施配置），设施清除 fireBlocked 与改变出口集合均并入第 7/8 步的事件与 L1 重算判定。
 */
public final class SimEngine {

    /**
     * AC-05-01 的取帧步。PRD 只要求「离屏渲染一帧」，未规定帧号；
     * 取第 40 步能同时存在已燃 cell 与仅被烟气扩散覆盖的 cell，
     * 避免火焰铺满全场后烟气灰像素被火焰色完全覆盖。
     */
    private static final int RENDER_STEP = 40;

    private final SimContext ctx;
    private FrameRenderer.FrameStats lastFrameStats;
    private boolean frameRendered;
    private FlowFieldSet flowFields;
    private FlowFieldRecomputeTrigger flowTrigger;
    private FacilityRegistry facilities;
    private final java.util.List<com.fasterxml.jackson.databind.node.ObjectNode> trajectoryBuffer = new java.util.ArrayList<>();
    private int sampleEvery;
    private int nextSampleStep;
    /** 交互式步进计数器（由 init() 归零；run() 与 step() 共用）。 */
    private int stepCount = 0;

    public SimEngine(SimContext ctx) {
        this.ctx = ctx;
    }

    public FrameRenderer.FrameStats lastFrameStats() {
        return lastFrameStats;
    }

    /**
     * 初始化运行期状态（FR-13/14/16 设施注册表、V0.2 Phase 2 全局流场、轨迹采样调度）。
     * 交互式服务端在每次加载/重置场景后调用一次；{@link #run()} 内部也会调用。
     */
    public void init() throws Exception {
        ctx.logger.info("SimEngine", "run_start",
                "scenario=" + ctx.config.scenarioId + " configHash=" + ctx.config.configHash);
        ctx.logger.info("SimEngine", "environment",
                "grid=" + ctx.grid.nx() + "x" + ctx.grid.ny()
                        + " fuelSource=" + FireModel.FUEL_SOURCE_ID
                        + " smokeModel=" + ctx.config.smoke.model
                        + " spawnSeed=" + ctx.spawnSeed);
        if (ctx.config.agents.count > 0) {
            ctx.logger.warn("SimEngine", "agent_module_pending",
                    "agents.count>0 but AgentModule behavior is placeholder; perception/decision/movement delegated to module");
        }

        // V0.2：初始化智能体模块（异常隔离，不崩溃内核）
        try {
            ctx.agentModule.init(new AgentModuleConfig(ctx.config), ctx);
        } catch (ConfigException ce) {
            abort("sim_error", ce.code(), "agent_module_init_failed", ce.render());
        } catch (SimException se) {
            abort("sim_error", "SIM-002", "agent_module_init_failed", se.getMessage());
        }

        // V0.3：设施注册表（FR-13/14/16）。init 期插件异常由注册表隔离为 facility_failed，
        // 只禁用该设施，不影响其他设施与仿真主循环（AC-13-02）。
        this.facilities = new FacilityRegistry(ctx.config, ctx);
        ctx.manifest.exitCountInitial = ctx.exitCountInitial;

        // V0.2 Phase 2：初始化全局流场（L1）；后续在每步第 8 步按触发条件重算
        if (!ctx.terminated) {
            this.flowTrigger = new FlowFieldRecomputeTrigger(
                    ctx.config.pathing.recomputeInterval, ctx.config.behavior.smokeBlockThreshold);
            this.flowFields = new FlowFieldSet(ctx.grid, ctx.config, ctx.smoke.field(), -1);
        }

        // V0.2：逐步 trajectory 采样（trajectoryInterval 秒 → 步）
        double ti = (ctx.config.outputs != null && ctx.config.outputs.trajectoryInterval > 0)
                ? ctx.config.outputs.trajectoryInterval : 1.0;
        this.sampleEvery = Math.max(1, (int) Math.round(ti / ctx.dt));
        this.nextSampleStep = 0;
        this.stepCount = 0;
        this.frameRendered = false;
        this.trajectoryBuffer.clear();
    }

    /**
     * 交互式单步推进：执行一次 §6.2.7 八步流水线并判定终止。
     *
     * @return 仍在进行返回 {@code true}；已终止（all_terminal/timeout/aborted）返回 {@code false}
     */
    public boolean step() throws Exception {
        if (ctx.terminated) {
            return false;
        }
        double time = stepCount * ctx.dt;
        stepOnce(stepCount, time);
        stepCount++;
        return !ctx.terminated;
    }

    /** 跑完整仿真并写盘；返回最终 manifest。等价于 init() + 循环 step() + finalizeRun()。 */
    public RunManifest run() throws Exception {
        init();
        if (!ctx.terminated) {
            try {
                while (!ctx.terminated && stepCount < ctx.config.simulation.maxSteps) {
                    step();
                }
            } catch (DivergenceGuard.DivergenceException e) {
                abort("sim_error", "SIM-001", "divergence", e.getMessage());
            }
        }
        return finalizeRun();
    }

    /** 设置中止态（被隔离的异常统一走此路径）。 */
    private void abort(String reason, String code, String logEvent, String message) {
        ctx.manifest.simulationStatus = "aborted";
        ctx.manifest.terminationReason = reason;
        if (!ctx.manifest.errorCodes.contains(code)) {
            ctx.manifest.errorCodes.add(code);
        }
        ctx.manifest.exitCode = 1;
        ctx.logger.error("SimEngine", logEvent, message, code);
        ctx.terminated = true;
    }

    /** 收尾：取帧、AC-05-01 校验、指标、采集模块输出（MOD-003）、关闭模块、写盘。 */
    public RunManifest finalizeRun() throws Exception {
        if (!frameRendered) {
            renderFrame();
        }
        // FR-20：记录最终帧实际生效的质量档位与像素尺度（经自动降档后），供审计与对比
        if (lastFrameStats != null) {
            ctx.manifest.renderAppliedQuality = ctx.renderer.appliedQuality();
            ctx.manifest.renderScale = ctx.renderer.scale();
        }
        if (!ctx.config.fireSources.isEmpty() && !lastFrameStats.passesAc0501()) {
            ctx.logger.error("SimEngine", "ac_05_01_failed",
                    "firePixels=" + lastFrameStats.firePixels + " smokePixels=" + lastFrameStats.smokePixels
                            + " rgbDistance=" + lastFrameStats.rgbDistance, "OUT-001");
            ctx.manifest.errorCodes.add("OUT-001");
            ctx.manifest.exitCode = 1;
        }

        ctx.manifest.finalStep = ctx.step;
        ctx.manifest.finalTime = ctx.time;
        // V1.1：记录实际生效的出口通行语义，避免新旧记录指标含义混淆
        ctx.manifest.exitFlow = RunManifest.ExitFlow.of(
                ctx.agentModule.exitFlowActive(), ExitFlowModel.specificFlowFromSystem());
        ctx.manifest.endTime = OffsetDateTime.now().format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
        // FR-14 AC-14-07：出口数量变化写入 manifest，保证对比实验可追溯
        if (facilities != null) {
            facilities.writeMetrics(ctx.runWriter);
            ctx.manifest.exitCountFinal = WindowPlugin.countActiveExits(ctx.grid);
        }

        // FR-15 AC-15-03：救援队到达时间进入指标（未启用/未到达保持 null）
        double rescueArrival = ctx.agentModule.rescueArrivalTime();
        if (rescueArrival >= 0) {
            ctx.runWriter.putMetric("rescue_arrival_time", rescueArrival);
        }

        // FR-09 / §9 指标字典：疏散/出口流量/拥堵/暴露/重选/失能/stuck/waiting
        double flowWindow = (ctx.config.outputs != null && ctx.config.outputs.exitFlowWindowSeconds > 0)
                ? ctx.config.outputs.exitFlowWindowSeconds : 10.0;
        AgentMetrics rawMetrics = ctx.agentModule.metrics();
        MetricsCollector.write(ctx, rawMetrics == null ? null : rawMetrics.toSnapshot(),
                ctx.time, ctx.dt, flowWindow);

        // V0.2：采集模块输出并校验（非整数/越界 cell → MOD-003）
        AgentOutput agentOut = null;
        boolean agentOutputValid = true;
        try {
            agentOut = ctx.agentModule.collectOutput();
            validateAgentOutput(agentOut);
        } catch (SimException se) {
            agentOutputValid = false;
            if (!ctx.manifest.errorCodes.contains(se.code())) {
                ctx.manifest.errorCodes.add(se.code());
            }
            ctx.manifest.exitCode = 1;
            ctx.logger.error("SimEngine", "agent_output_invalid", se.getMessage(), se.code());
        }

        // V0.2：用逐步采样的 trajectoryBuffer；若最后一步未采样且输出有效，补一帧最终状态
        ArrayNode trajectoryRows = new ObjectMapper().createArrayNode();
        if (agentOutputValid) {
            for (com.fasterxml.jackson.databind.node.ObjectNode row : trajectoryBuffer) {
                trajectoryRows.add(row);
            }
            // 补最终帧（如果 buffer 最后一帧不是当前 step）
            boolean hasFinalFrame = !trajectoryBuffer.isEmpty()
                    && trajectoryBuffer.get(trajectoryBuffer.size() - 1).get("step").asInt() == ctx.step;
            if (!hasFinalFrame && agentOut != null && agentOut.frames != null) {
                ObjectMapper m = new ObjectMapper();
                for (AgentOutput.AgentFrame f : agentOut.frames) {
                    if (f.cell == null || f.cell.length != 2) continue;
                    com.fasterxml.jackson.databind.node.ObjectNode row = m.createObjectNode();
                    row.put("manifestId", ctx.manifest.manifestId);
                    row.put("step", ctx.step);
                    row.put("time", ctx.time);
                    row.put("agentId", f.agentId);
                    row.putArray("cell").add(f.cell[0]).add(f.cell[1]);
                    int facing = f.facing & 7;
                    int vx = 0, vy = 0;
                    switch (facing) {
                        case 0: vy = -1; break;
                        case 1: vx = 1; vy = -1; break;
                        case 2: vx = 1; break;
                        case 3: vx = 1; vy = 1; break;
                        case 4: vy = 1; break;
                        case 5: vx = -1; vy = 1; break;
                        case 6: vx = -1; break;
                        case 7: vx = -1; vy = -1; break;
                    }
                    row.putArray("velocity").add(vx).add(vy);
                    row.put("state", f.state);
                    row.put("smokeExposure", f.smokeExposure);
                    row.put("facing", facing);
                    trajectoryRows.add(row);
                }
            }
        }

        try {
            // §7.6：jsonl 为 output.json#/trajectory 的流式存档，两形态同源
            ctx.trajectory.writeRows(trajectoryRows);
            ctx.runWriter.writeAll(ctx.manifest, trajectoryRows);
        } catch (OutputException e) {
            ctx.logger.error("SimEngine", "output_invalid", e.getMessage(), e.code());
            throw e;
        } finally {
            try {
                ctx.agentModule.shutdown();
            } catch (Exception ignored) {
                // 关闭异常不阻断结果输出
            }
        }
        return ctx.manifest;
    }

    /** MOD-003：Agent 位置必须为整数且在网格内。 */
    private void validateAgentOutput(AgentOutput out) throws SimException {
        if (out == null || out.frames == null) {
            return;
        }
        for (AgentOutput.AgentFrame f : out.frames) {
            if (f.cell == null || f.cell.length != 2) {
                throw new SimException("MOD-003", "agent cell coordinate missing");
            }
            int ix = f.cell[0];
            int iy = f.cell[1];
            if (ix < 0 || iy < 0 || ix >= ctx.grid.nx() || iy >= ctx.grid.ny()) {
                throw new SimException("MOD-003", "agent cell out of bounds: [" + ix + "," + iy + "]");
            }
        }
    }

    /** FR-05 / AC-05-01：2D 离屏一帧，不启用 3D；可视化不可用不影响仿真。 */
    private void renderFrame() {
        // V1.2 内核解耦：渲染器只吃逐 cell 标量场，不再持有火/烟模型。
        lastFrameStats = ctx.renderer.render(
                new FrameRenderer.FieldInput(ctx.fire.intensity(), ctx.smoke.isEnabled(),
                        ctx.smoke.field(), (float) ctx.config.fire.fireBlockThreshold),
                0.0);
        try {
            ctx.renderer.writePng(ctx.runDir.resolve("frame.png"));
        } catch (Exception e) {
            ctx.logger.warn("SimEngine", "render_unavailable", "frame.png not written: " + e.getMessage());
        }
        frameRendered = true;
        ctx.logger.info("SimEngine", "frame_rendered",
                "step=" + ctx.step + " firePixels=" + lastFrameStats.firePixels
                        + " smokePixels=" + lastFrameStats.smokePixels
                        + " rgbDistance=" + lastFrameStats.rgbDistance);
    }

    /** §6.2.7：8 步顺序硬编码。 */
    private void stepOnce(int step, double time) {
        ctx.step = step;
        ctx.time = time;

        // 1. 火焰更新
        List<FireModel.FireBlockChange> changes = ctx.fire.step(step, time);

        // 2. 烟气更新（读的是本步已更新的火焰强度）
        ctx.smoke.step(ctx.dt);

        // 3. 设施更新（FR-13/14/16）：插件可改变 fireBlocked（extinguish）与出口集合（window/close）
        updateFacilities(step, time);
        List<FireModel.FireBlockChange> facilityChanges = drainFacilityFireChanges();

        // 4~6. Agent 感知→决策→移动：统一委托给 AgentModule（其内部完成子步骤）
        perceive();

        // V0.2：按 trajectoryInterval 采样 agent 帧
        if (step == nextSampleStep) {
            sampleAgents(step, time);
            nextSampleStep += sampleEvery;
        }

        // 7. 指标采集：fire_block_changed（火焰自身 + 设施 extinguish 清除）
        collectMetrics(changes, step, time);
        collectFacilityMetrics(facilityChanges, step, time);

        // 8. 流场周期重算判断（V0.2 Phase 2：§6.2.2 L1）
        maybeRecomputeFlowField(step, time, changes, facilityChanges);

        checkTermination(step, time);
        // §6.2.7 第 8 步之后取一帧用于 AC-05-01；取帧不参与状态更新
        if (!frameRendered && (step >= RENDER_STEP || ctx.terminated)) {
            renderFrame();
        }
    }

    /**
     * §6.2.7 第 3 步：设施更新。
     *
     * <p>出口集合发生变化（窗户破拆开启 / 预设关闭）时：标记 L1 出口触发、版本号 +1 供智能体模块
     * 感知并重算，并写入 {@code agent_reroute} 事件（AC-14-06）。
     */
    private void updateFacilities(int step, double time) {
        boolean changed = false;
        if (facilities != null) {
            facilities.update(new FacilityContext(ctx, ctx.agentView, step, time), ctx.dt);
            if (facilities.hasPendingExitChange()) {
                facilities.clearExitChanges();
                changed = true;
            }
        }
        // 人工干预（/blockExit）：与设施关窗走同一收口，保证副作用一致
        if (ctx.pendingExitChange) {
            ctx.pendingExitChange = false;
            changed = true;
        }
        if (!changed) {
            return;
        }
        ctx.exitSetVersion++;
        if (flowTrigger != null) {
            flowTrigger.markExitChanged();
        }
        Map<String, Object> extras = new LinkedHashMap<String, Object>();
        extras.put("reason", "exit_set_changed");
        extras.put("exitCount", WindowPlugin.countActiveExits(ctx.grid));
        ctx.runWriter.addEvent("agent_reroute", step, time, extras);
    }

    /** 排空设施效果造成的 fireBlocked 变化（AC-13-04）。 */
    private List<FireModel.FireBlockChange> drainFacilityFireChanges() {
        if (ctx.pendingFireBlockChanges.isEmpty()) {
            return java.util.Collections.emptyList();
        }
        List<FireModel.FireBlockChange> out =
                new java.util.ArrayList<FireModel.FireBlockChange>(ctx.pendingFireBlockChanges);
        ctx.pendingFireBlockChanges.clear();
        return out;
    }

    /** 第 4~6 步：调用模块一次步进；异常隔离为 SIM-002。 */
    private void perceive() {
        try {
            ctx.agentModule.step(ctx, ctx.dt);
        } catch (SimException se) {
            abort("sim_error", "SIM-002", "agent_module_step_failed", se.getMessage());
        }
    }

    /** 采样当前所有 agent 的帧，加入 trajectoryBuffer。 */
    private void sampleAgents(int step, double time) {
        try {
            AgentOutput out = ctx.agentModule.collectOutput();
            if (out == null || out.frames == null) return;
            ObjectMapper m = new ObjectMapper();
            for (AgentOutput.AgentFrame f : out.frames) {
                if (f.cell == null || f.cell.length != 2) continue;
                com.fasterxml.jackson.databind.node.ObjectNode row = m.createObjectNode();
                row.put("manifestId", ctx.manifest.manifestId);
                row.put("step", step);
                row.put("time", time);
                row.put("agentId", f.agentId);
                row.putArray("cell").add(f.cell[0]).add(f.cell[1]);
                int facing = f.facing & 7;
                int vx = 0, vy = 0;
                switch (facing) {
                    case 0: vy = -1; break;
                    case 1: vx = 1; vy = -1; break;
                    case 2: vx = 1; break;
                    case 3: vx = 1; vy = 1; break;
                    case 4: vy = 1; break;
                    case 5: vx = -1; vy = 1; break;
                    case 6: vx = -1; break;
                    case 7: vx = -1; vy = -1; break;
                }
                row.putArray("velocity").add(vx).add(vy);
                row.put("state", f.state);
                row.put("smokeExposure", f.smokeExposure);
                row.put("facing", facing);
                trajectoryBuffer.add(row);
            }
        } catch (Exception ignored) {
            // 采样失败不阻断仿真
        }
    }

    /**
     * §6.2.2 L1 全局流场重算判断。触发条件（AC-07-06）：出口变化 / 火焰可通行性变化 /
     * 烟气跨 block 阈值 / 周期 recomputeInterval。重算用当前步的烟气浓度快照，结果供
     * Phase 3 出口选择评分使用（两次重算之间为过时快照，预期行为）。
     */
    private void maybeRecomputeFlowField(int step, double time,
                                         List<FireModel.FireBlockChange> fireChanges,
                                         List<FireModel.FireBlockChange> facilityChanges) {
        if (!fireChanges.isEmpty() || !facilityChanges.isEmpty()) {
            flowTrigger.markFireBlockedChanged();
        }
        if (flowTrigger.shouldRecompute(step, ctx.smoke.field())) {
            long t0 = System.nanoTime();
            this.flowFields = new FlowFieldSet(ctx.grid, ctx.config, ctx.smoke.field(), step);
            long costMs = (System.nanoTime() - t0) / 1_000_000;
            flowTrigger.onRecomputed();
            ctx.logger.info("SimEngine", "flowfield_recomputed",
                    "step=" + step + " exitCount=" + flowFields.exitCount() + " costMs=" + costMs);
        }
    }

    private void collectMetrics(List<FireModel.FireBlockChange> changes, int step, double time) {
        for (FireModel.FireBlockChange c : changes) {
            Map<String, Object> extras = new LinkedHashMap<String, Object>();
            int[] cell = {ctx.grid.ix(c.cellIndex), ctx.grid.iy(c.cellIndex)};
            extras.put("cell", cell);
            extras.put("reason", c.blocked ? "fire_intensity_over_threshold" : "fire_intensity_below_threshold");
            ctx.runWriter.addEvent("fire_block_changed", step, time, extras);
        }
    }

    /** 设施 extinguish 造成的阻断清除，事件 reason 与火焰自身变化区分（AC-13-04）。 */
    private void collectFacilityMetrics(List<FireModel.FireBlockChange> changes, int step, double time) {
        for (FireModel.FireBlockChange c : changes) {
            Map<String, Object> extras = new LinkedHashMap<String, Object>();
            int[] cell = {ctx.grid.ix(c.cellIndex), ctx.grid.iy(c.cellIndex)};
            extras.put("cell", cell);
            extras.put("reason", c.blocked ? "fire_intensity_over_threshold" : "facility_extinguish");
            ctx.runWriter.addEvent("fire_block_changed", step, time, extras);
        }
    }

    /** §6.2.8 结束条件：终态集合 / maxSteps / maxTime / 空场景。 */
    private void checkTermination(int step, double time) {
        // 已被隔离异常置为中止时，保留 aborted 状态，不被此处覆盖
        if (ctx.terminated) {
            return;
        }
        if (ctx.config.agents.count == 0) {
            ctx.manifest.simulationStatus = "complete";
            ctx.manifest.terminationReason = "empty_scenario";
            ctx.terminated = true;
            return;
        }
        // §6.2.8 规则 1：所有 Agent 状态 ∈ {evacuated, incapacitated} → complete/all_terminal
        if (ctx.agentModule != null && ctx.agentModule.allAgentsTerminal()) {
            ctx.manifest.simulationStatus = "complete";
            ctx.manifest.terminationReason = "all_terminal";
            ctx.terminated = true;
            return;
        }
        if (time + ctx.dt >= ctx.config.simulation.maxTime - 1e-12) {
            ctx.manifest.simulationStatus = "timeout";
            ctx.manifest.terminationReason = "max_time";
            ctx.terminated = true;
            return;
        }
        if (step + 1 >= ctx.config.simulation.maxSteps) {
            ctx.manifest.simulationStatus = "timeout";
            ctx.manifest.terminationReason = "max_steps";
            ctx.terminated = true;
            // 预算耗尽必须说清楚"还差多少"，否则看起来像"场景跑不动"（BIM 就踩过这个坑）
            int active = countActive();
            ctx.logger.warn("SimEngine", "budget_exhausted",
                    "步数预算耗尽: maxSteps=" + ctx.config.simulation.maxSteps
                            + "，参考需要约 " + ctx.stepBudgetEstimate + " 步"
                            + (StepBudget.sufficient(ctx.config.simulation.maxSteps, ctx.stepBudgetEstimate)
                                    ? "（预算本应够用，可能是绕行/排队异常）" : "（预算明显偏小，建议调大 maxSteps）")
                            + "；仍有 " + active + " 人未到终态");
        }
    }

    /** 当前未到终态的人数；无模块时按配置人数计。 */
    private int countActive() {
        if (ctx.agentModule == null) {
            return ctx.config.agents == null ? 0 : ctx.config.agents.count;
        }
        int active = 0;
        for (com.masonfire.agent.AgentOutput.AgentFrame f : ctx.agentModule.collectOutput().frames) {
            if (!"evacuated".equals(f.state) && !"incapacitated".equals(f.state)) {
                active++;
            }
        }
        return active;
    }

    /**
     * 环境场摘要（SHA-256），用于 M1 三次同种子运行的火焰/烟气场一致性比对。
     * 只用整数化的浮点位模式，不做跨 JVM 浮点格式化。
     */
    public String environmentDigest() {
        StringBuilder sb = new StringBuilder();
        float[] f = ctx.fire.intensity();
        double[] s = ctx.smoke.field();
        sb.append(f.length).append(':');
        for (float v : f) {
            sb.append(Float.floatToIntBits(v)).append(',');
        }
        sb.append('|').append(s.length).append(':');
        for (double v : s) {
            sb.append(Double.doubleToLongBits(v)).append(',');
        }
        return com.masonfire.config.ConfigHasher.sha256(sb.toString());
    }
}
