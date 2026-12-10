package com.masonfire.agent;

import com.masonfire.grid.Grid2D;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class MovementResolverTest {

    /** 5x5 矩形，内部 3x3 为 floor（1..3），(1,1) 与 (3,1) 各为一个出口。 */
    private Grid2D exitCorridor() {
        Grid2D g = Grid2D.rectangle(5, 5);
        // 把 (1,1) 标为出口（西端）
        g.setCellTypeAt(g.index(1, 1), Grid2D.EXIT);
        g.setCellTypeAt(g.index(3, 1), Grid2D.EXIT);
        return g;
    }

    @Test
    void accumulatorAccumulatesBeforeMove() {
        Grid2D g = exitCorridor();
        AgentRecords r = new AgentRecords(1, g.size());
        // agent 从 (2,1) 朝东（facing=2）朝 (3,1) 出口
        int start = g.index(2, 1);
        r.cellIndex[0] = start;
        r.facing[0] = 2;
        r.occupy(start);

        // baseSpeed=1.0 cell/s, dt=0.5s → 500 milli/step，不到 1000 不移动
        MovementResolver m = new MovementResolver(g, r, 2, 2, 1.0, 0.0);
        m.resolve(new double[g.size()], 500.0, 1, 0.5);
        assertEquals(start, r.cellIndex[0]);
        assertEquals(500, r.moveAccumulatorMilli[0]);

        // 第二步累计到 1000，移动 1 cell 到 (3,1) 出口
        m.resolve(new double[g.size()], 500.0, 2, 0.5);
        assertEquals(g.index(3, 1), r.cellIndex[0]);
        assertEquals(AgentState.EVACUATED, r.state(0));
    }

    @Test
    void blockedTarget_doesNotConsumeAccumulator() {
        Grid2D g = exitCorridor();
        AgentRecords r = new AgentRecords(1, g.size());
        // agent 从 (1,1) 出口 cell 朝西（facing=6）→ (0,1) 是墙
        int start = g.index(1, 1);
        r.cellIndex[0] = start;
        r.facing[0] = 6;
        r.occupy(start);

        MovementResolver m = new MovementResolver(g, r, 2, 2, 2.0, 0.0);
        m.resolve(new double[g.size()], 500.0, 1, 0.5);
        // 累加器 = 2.0 * 1000 * 0.5 = 1000，但被墙挡住，不扣
        assertEquals(start, r.cellIndex[0]);
        assertEquals(1000, r.moveAccumulatorMilli[0]);
        assertEquals(AgentState.WAITING, r.state(0));
    }

    @Test
    void capacityFull_waitsWithoutConsuming() {
        Grid2D g = exitCorridor();
        AgentRecords r = new AgentRecords(2, g.size());
        // agent0 在 (2,1)，朝东 facing=2，目标 (3,1)
        int a0 = g.index(2, 1);
        r.cellIndex[0] = a0;
        r.facing[0] = 2;
        r.occupy(a0);
        // agent1 已经在 (3,1)，占满 cellCapacity=1
        int a1 = g.index(3, 1);
        r.cellIndex[1] = a1;
        r.facing[1] = 0;
        r.occupy(a1);

        MovementResolver m = new MovementResolver(g, r, 1, 2, 2.0, 0.0);
        m.resolve(new double[g.size()], 500.0, 1, 0.5);
        // agent0 应该等待，不移动
        assertEquals(a0, r.cellIndex[0]);
        assertEquals(AgentState.WAITING, r.state(0));
    }

    @Test
    void serialOrder_lowerIdGoesFirst() {
        Grid2D g = exitCorridor();
        AgentRecords r = new AgentRecords(2, g.size());
        // 两个 agent 都想进 (3,1)，cellCapacity=1
        // agent0 在 (2,1) 朝东，agent1 在 (3,2) 朝北（facing=0）
        int a0 = g.index(2, 1);
        r.cellIndex[0] = a0;
        r.facing[0] = 2;
        r.occupy(a0);
        int a1 = g.index(3, 2);
        r.cellIndex[1] = a1;
        r.facing[1] = 0;
        r.occupy(a1);

        MovementResolver m = new MovementResolver(g, r, 1, 2, 2.0, 0.0);
        m.resolve(new double[g.size()], 500.0, 1, 0.5);
        // agent0 先处理，先进 (3,1)；agent1 后处理，cell 已满
        assertEquals(g.index(3, 1), r.cellIndex[0]);
        assertEquals(AgentState.EVACUATED, r.state(0));
        assertEquals(a1, r.cellIndex[1]);
        assertEquals(AgentState.WAITING, r.state(1));
    }

    @Test
    void maxCellsPerStep_capsMovement() {
        Grid2D g = exitCorridor();
        AgentRecords r = new AgentRecords(1, g.size());
        // 在 (3,3) 朝西 facing=6，maxCellsPerStep=1
        int start = g.index(3, 3);
        r.cellIndex[0] = start;
        r.facing[0] = 6;
        r.occupy(start);

        // baseSpeed=10 cell/s, dt=0.1s → 1000 milli/step，但 max=1
        MovementResolver m = new MovementResolver(g, r, 5, 1, 10.0, 0.0);
        m.resolve(new double[g.size()], 500.0, 1, 0.1);
        assertEquals(g.index(2, 3), r.cellIndex[0]);
        // 剩余累加器应保留
        assertEquals(0, r.moveAccumulatorMilli[0]); // 1000 - 1000 = 0
    }

    /** 一格朝墙的智能体：走不动，但停令计数与移动无关，便于精确数「停了几步」。 */
    private MovementResolver stuckFacingWall(AgentRecords r, Grid2D g) {
        int start = g.index(1, 1);
        r.cellIndex[0] = start;
        r.facing[0] = 6;
        r.occupy(start);
        return new MovementResolver(g, r, 2, 2, 1.0, 0.0);
    }

    @Test
    @DisplayName("AC-M1-51: 占空比停令每 period 步只停 steps 步，其余照走")
    void orderHoldDuty_stopsOnlyFractionOfSteps() {
        Grid2D g = exitCorridor();
        AgentRecords r = new AgentRecords(1, g.size());
        MovementResolver m = stuckFacingWall(r, g);
        // 每 5 步停 2 步：跑 3 个完整周期，恰好停 6 步
        m.setOrderHold(2, 0, null, 500.0, 5);
        assertEquals(5, m.orderHoldPeriod());
        assertEquals(1, m.orderHoldAssigned());
        for (int s = 1; s <= 15; s++) {
            m.resolve(new double[g.size()], 500.0, s, 0.5);
        }
        assertEquals(6, m.orderHoldAgentSteps(), "15 步 × 2/5 占空比 = 6 个人·步");
    }

    @Test
    @DisplayName("AC-M1-51: period=0 逐位等于一次性停令")
    void orderHoldDuty_zeroPeriodKeepsOneShot() {
        Grid2D g = exitCorridor();
        AgentRecords r = new AgentRecords(1, g.size());
        MovementResolver m = stuckFacingWall(r, g);
        m.setOrderHold(3, 0, null, 500.0, 0);
        assertEquals(0, m.orderHoldPeriod());
        for (int s = 1; s <= 10; s++) {
            m.resolve(new double[g.size()], 500.0, s, 0.5);
        }
        assertEquals(3, m.orderHoldAgentSteps(), "一次性停令用完就恢复，不会循环");
    }

    @Test
    @DisplayName("AC-M1-51: 清除后占空比也一起归零")
    void orderHoldDuty_clearedByClear() {
        Grid2D g = exitCorridor();
        AgentRecords r = new AgentRecords(1, g.size());
        MovementResolver m = stuckFacingWall(r, g);
        m.setOrderHold(2, 0, null, 500.0, 5);
        m.clearOrderHold();
        assertEquals(0, m.orderHoldPeriod());
        assertEquals(0, m.orderHoldAssigned());
        for (int s = 1; s <= 10; s++) {
            m.resolve(new double[g.size()], 500.0, s, 0.5);
        }
        assertEquals(0, m.orderHoldAgentSteps(), "清除后不应再有停令人·步");
    }

    @Test
    @DisplayName("AC-M1-52: 参数化停按占空比累计人·步，且周期固定 20")
    void stopDuty_accumulatesByDutyRatio() {
        Grid2D g = exitCorridor();
        AgentRecords r = new AgentRecords(1, g.size());
        MovementResolver m = stuckFacingWall(r, g);
        assertEquals(0.0, m.stopDuty(), 1e-9, "默认关闭");
        m.setStopDuty(0.4);
        assertEquals(8, Math.round(0.4 * MovementResolver.STOP_DUTY_PERIOD), 1e-9);
        // 跑 100 步 = 5 个周期，40% 应恰好停 40 步
        for (int s = 1; s <= 100; s++) {
            m.resolve(new double[g.size()], 500.0, s, 0.5);
        }
        assertEquals(40, m.stopDutyAgentSteps(), "100 步 × 0.4 = 40 个人·步");
    }

    @Test
    @DisplayName("AC-M1-52: 参数化停与指令停令叠加时参数化优先，且两者观测分开计数")
    void stopDuty_takesPrecedenceOverOrderHold() {
        Grid2D g = exitCorridor();
        AgentRecords r = new AgentRecords(1, g.size());
        MovementResolver m = stuckFacingWall(r, g);
        m.setOrderHold(5, 0, null, 500.0, 0);
        m.setStopDuty(1.0);
        for (int s = 1; s <= 10; s++) {
            m.resolve(new double[g.size()], 500.0, s, 0.5);
        }
        assertEquals(10, m.stopDutyAgentSteps(), "占空比 1.0 = 全程停");
        assertEquals(0, m.orderHoldAgentSteps(), "参数化停先消费，指令停令不再计一次");
    }

    @Test
    @DisplayName("AC-M1-52: 清零占空比后逐步恢复通行")
    void stopDuty_zeroRestoresMovement() {
        Grid2D g = exitCorridor();
        AgentRecords r = new AgentRecords(1, g.size());
        MovementResolver m = stuckFacingWall(r, g);
        m.setStopDuty(1.0);
        m.resolve(new double[g.size()], 500.0, 1, 0.5);
        assertEquals(1, m.stopDutyAgentSteps());
        m.setStopDuty(0.0);
        m.resolve(new double[g.size()], 500.0, 2, 0.5);
        assertEquals(1, m.stopDutyAgentSteps(), "关闭后不再增加");
        assertEquals(0, m.stopDutyWaits(), "本步无人被停");
    }
}
