package com.masonfire.agent;

/**
 * PRD-PROD v2.6 §6.2.3 智能体状态机。
 *
 * <p>moving → waiting → stuck 均可恢复；evacuated / incapacitated 为终态。
 * 持久化时用 ordinal() 写入 byte[]，避免对象数组。
 */
public enum AgentState {
    MOVING,
    WAITING,
    STUCK,
    EVACUATED,
    INCAPACITATED;

    public byte code() {
        return (byte) ordinal();
    }

    public static AgentState of(byte code) {
        AgentState[] v = values();
        if (code < 0 || code >= v.length) {
            throw new IllegalArgumentException("bad agent state code: " + code);
        }
        return v[code];
    }

    public boolean isTerminal() {
        return this == EVACUATED || this == INCAPACITATED;
    }

    public boolean isActive() {
        return this == MOVING || this == WAITING || this == STUCK;
    }
}
