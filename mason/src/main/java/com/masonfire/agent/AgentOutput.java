package com.masonfire.agent;

import java.util.ArrayList;
import java.util.List;

/**
 * 每帧智能体状态快照（docs/spec/agent-module.md §6）。
 *
 * <p>{@code cell} 必须为整数坐标 {@code [ix,iy]}；非整数或越界由引擎在
 * {@code collectOutput} 时校验（MOD-003）。
 */
public class AgentOutput {

    public static class AgentFrame {
        public String agentId;                  // agent-0000 起连续
        public int[] cell = {0, 0};             // 整数 [ix,iy]
        public double[] velocity = {0.0, 0.0};  // cell/s
        public String state;                    // moving/waiting/stuck/evacuated/incapacitated
        public double smokeExposure;            // ppm·s 累计
        public int facing;                      // 0..7
    }

    public List<AgentFrame> frames = new ArrayList<AgentFrame>();
}
