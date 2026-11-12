package com.masonfire.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.masonfire.agent.AgentModule;
import com.masonfire.agent.AgentModuleConfig;
import com.masonfire.agent.AgentOutput;
import com.masonfire.agent.FlowFieldRecomputeTrigger;
import com.masonfire.agent.FlowFieldSet;
import com.masonfire.config.ConfigException;
import com.masonfire.config.SimException;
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
 * 3 仍为空实现（FR-13/14/15 设施，V0.3）。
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
    private final java.util.List<com.fasterxml.jackson.databind.node.ObjectNode> trajectoryBuffer = new java.util.ArrayList<>();
    private int sampleEvery;
    private int nextSampleStep;

    public SimEngine(SimContext ctx) {
        this.ctx = ctx;
    }

    public FrameRenderer.FrameStats lastFrameStats() {
        return lastFrameStats;
    }

    /** 跑完整仿真并写盘；返回最终 manifest。 */
    public RunManifest run() throws Exception {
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

        if (!ctx.terminated) {
            try {
                for (int step = 0; step < ctx.config.simulation.maxSteps; step++) {
                    double time = step * ctx.dt;
                    stepOnce(step, time);
                    // §6.2.7 第 8 步之后取一帧用于 AC-05-01；取帧不参与状态更新
                    if (!frameRendered && (step >= RENDER_STEP || ctx.terminated)) {
                        renderFrame();
                    }
                    if (ctx.terminated) {
                        break;
                    }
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
    private RunManifest finalizeRun() throws Exception {
        if (!frameRendered) {
            renderFrame();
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
        ctx.manifest.endTime = OffsetDateTime.now().format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);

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
        lastFrameStats = ctx.renderer.render(ctx.fire, ctx.smoke,
                0.0, (float) ctx.config.fire.fireBlockThreshold);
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

        // 3. 设施更新（FR-13/14/16，V0.3 挂账）
        updateFacilities();

        // 4~6. Agent 感知→决策→移动：统一委托给 AgentModule（其内部完成子步骤）
        perceive();

        // V0.2：按 trajectoryInterval 采样 agent 帧
        if (step == nextSampleStep) {
            sampleAgents(step, time);
            nextSampleStep += sampleEvery;
        }

        // 7. 指标采集：M1 只记录 fire_block_changed 事件
        collectMetrics(changes, step, time);

        // 8. 流场周期重算判断（V0.2 Phase 2：§6.2.2 L1）
        maybeRecomputeFlowField(step, time, changes);

        checkTermination(step, time);
    }

    private void updateFacilities() {
        // M1/V0.2 Phase 1 no-op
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
    private void maybeRecomputeFlowField(int step, double time, List<FireModel.FireBlockChange> fireChanges) {
        if (!fireChanges.isEmpty()) {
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

    /** §6.2.8 结束条件（M1 无终态集合，按 maxSteps/maxTime/空场景判定）。 */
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
        }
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
