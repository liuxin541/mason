package com.masonfire.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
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
 * <p>M1 只跑环境：3/4/5/6/8 为空实现（FR-07/07b/13/14/15 挂账 V0.2/V0.3），
 * 7 只采集 environment 事件（fire_block_changed）。顺序仍完整保留，
 * 后续接入模块时只需填对应方法，不改循环。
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
                    "agents.count>0 but AgentModule is out of M1 scope; perception/decision/movement stay empty");
        }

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
            ctx.manifest.simulationStatus = "aborted";
            ctx.manifest.terminationReason = "sim_error";
            ctx.manifest.errorCodes.add("SIM-001");
            ctx.manifest.exitCode = 1;
            ctx.logger.error("SimEngine", "divergence", e.getMessage(), "SIM-001");
        }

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
        ctx.logger.info("SimEngine", "run_end",
                "status=" + ctx.manifest.simulationStatus + " reason=" + ctx.manifest.terminationReason
                        + " steps=" + ctx.manifest.finalStep + " digest=" + environmentDigest());

        ArrayNode trajectoryRows = new ObjectMapper().createArrayNode(); // M1: 无 Agent 轨迹行
        try {
            ctx.runWriter.writeAll(ctx.manifest, trajectoryRows);
        } catch (OutputException e) {
            ctx.logger.error("SimEngine", "output_invalid", e.getMessage(), e.code());
            throw e;
        }
        return ctx.manifest;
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

        // 4. Agent 感知（V0.2 挂账）
        perceive();

        // 5. Agent 决策（V0.2 挂账）
        decide();

        // 6. Agent 移动（V0.2 挂账）
        move();

        // 7. 指标采集：M1 只记录 fire_block_changed 事件
        collectMetrics(changes, step, time);

        // 8. 流场周期重算判断（V0.2 挂账）
        maybeRecomputeFlowField();

        checkTermination(step, time);
    }

    private void updateFacilities() {
        // M1 no-op
    }

    private void perceive() {
        // M1 no-op
    }

    private void decide() {
        // M1 no-op
    }

    private void move() {
        // M1 no-op
    }

    private void maybeRecomputeFlowField() {
        // M1 no-op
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
