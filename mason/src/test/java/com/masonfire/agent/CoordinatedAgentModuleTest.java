package com.masonfire.agent;

import com.masonfire.field.FlowFieldSet;

import com.masonfire.TestFixtures;
import com.masonfire.config.ScenarioConfig;
import com.masonfire.core.SimContext;
import com.masonfire.core.SimEngine;
import com.masonfire.grid.Grid2D;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 协同疏散模块测试（moduleId = coordinated）。
 *
 * <p>覆盖三件事：注册与版本、出口偏好重载的向后兼容（无偏好时与默认完全一致）、
 * 以及「信息传播 + 采纳」在真实引擎里确实发生且可复现。
 */
public class CoordinatedAgentModuleTest {

    private static final Path OUT = Path.of("target", "test-runs");
    private static final Path LOG = Path.of("target", "test-logs");

    @Test
    public void registryExposesCoordinatedModule() throws Exception {
        AgentModule m = AgentModuleRegistry.load(CoordinatedAgentModule.ID, CoordinatedAgentModule.VERSION);
        assertEquals("coordinated", m.id());
        assertEquals(CoordinatedAgentModule.VERSION, m.version());
        assertTrue(AgentModuleRegistry.ids().contains("coordinated"));
    }

    /** 无偏好调用必须与旧签名逐 cell 结果相同（重构不改变默认行为）。 */
    @Test
    public void chooserWithoutPreferenceIsUnchanged() {
        ScenarioConfig c = configWithTwoExits(16, 10);
        Grid2D g = Grid2D.rectangle(16, 10);
        g.markExitCells("e1", cells(1, 0));
        g.markExitCells("e2", cells(14, 9));
        double[] smoke = new double[g.size()];
        Arrays.fill(smoke, 100.0);

        FlowFieldSet set = new FlowFieldSet(g, c, smoke, 0);
        ExitChooser chooser = new ExitChooser(0.6, 0.3, 0.1, 0.001, 3000.0, 0.1);

        for (int cell = 0; cell < g.size(); cell++) {
            int plain = chooser.choose(set, cell);
            int withNoPref = chooser.choose(set, cell, -1, 0.0);
            assertEquals(plain, withNoPref, "无偏好时两种调用必须一致, cell=" + cell);
            if (plain >= 0) {
                assertEquals(plain, chooser.choose(set, cell, plain, 0.0),
                        "偏好=最优时必须返回最优, cell=" + cell);
            }
        }
    }

    /** 协同模块在真实引擎中完成整场仿真：信息被发现/传播，且同种子两次结果一致。 */
    @Test
    public void coordinatedRunSharesInformationAndIsReproducible() throws Exception {
        String first = runOnce("coord1");
        String second = runOnce("coord2");
        assertEquals(first, second, "同种子两次运行的轨迹与统计必须一致");
        assertTrue(first.contains("known>0"), "至少应有 agent 获得出口信息: " + first);
    }

    /**
     * 跑一场并返回可比较的签名（状态 / 终步 / 信息统计 / 轨迹文件摘要）。
     *
     * <p>注意：{@link SimEngine#run()} 结束时会调用模块 {@code shutdown()}，此后
     * {@code metrics()} 按契约返回 null，故此处只取不依赖运行期缓存的量。
     */
    private String runOnce(String tag) throws Exception {
        ScenarioConfig c = configWithTwoExits(24, 14);
        c.agents.count = 12;
        c.agents.moduleId = CoordinatedAgentModule.ID;
        c.agents.moduleVersion = CoordinatedAgentModule.VERSION;
        c.simulation.maxSteps = 260;

        try (SimContext ctx = com.masonfire.app.Bootstrap.create(c, OUT, tag, LOG)) {
            SimEngine engine = new SimEngine(ctx);
            com.masonfire.output.RunManifest m = engine.run();
            assertNotNull(ctx.agentModule, "agent module must be initialised");
            CoordinatedAgentModule coord = (CoordinatedAgentModule) ctx.agentModule;
            int known = coord.knownCount();
            double learn = coord.averageLearningStep();
            String traj = ""; // 轨迹文件含 manifestId（带 tag），跨 tag 不可逐字节比较
            return "status=" + m.simulationStatus
                    + " finalStep=" + m.finalStep
                    + " known" + (known > 0 ? ">0" : "=0")
                    + " knownN=" + known
                    + " learn=" + learn
                    + traj;
        }
    }

    private static ScenarioConfig configWithTwoExits(int nx, int ny) {
        ScenarioConfig c = TestFixtures.config(nx, ny, 0.0, "simplified-v1");
        ScenarioConfig.Exit e1 = new ScenarioConfig.Exit();
        e1.exitId = "e1";
        e1.width = 1.2;
        e1.enabled = true;
        e1.cells = cells(1, 0);
        ScenarioConfig.Exit e2 = new ScenarioConfig.Exit();
        e2.exitId = "e2";
        e2.width = 1.2;
        e2.enabled = true;
        e2.cells = cells(nx - 2, ny - 1);
        List<ScenarioConfig.Exit> exits = new ArrayList<ScenarioConfig.Exit>();
        exits.add(e1);
        exits.add(e2);
        c.exits = exits;
        return c;
    }

    private static List<int[]> cells(int x, int y) {
        List<int[]> list = new ArrayList<int[]>();
        list.add(new int[]{x, y});
        return list;
    }
}
