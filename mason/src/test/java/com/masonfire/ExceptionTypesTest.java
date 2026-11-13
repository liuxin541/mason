package com.masonfire;

import com.masonfire.analysis.AnalysisException;
import com.masonfire.config.ConfigException;
import com.masonfire.config.SimException;
import com.masonfire.output.OutputException;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 各模块异常类型（此前 OutputException 42.9% / SimException 57.1% / ConfigException 83.3% / AnalysisException 80%）。
 * 保证错误码与渲染格式（[CODE] path: message / CODE: message）在诊断链路中稳定可用。
 */
class ExceptionTypesTest {

    @Test
    @DisplayName("OutputException：错误码可读、支持 cause")
    void outputException() {
        OutputException e = new OutputException("OUT-001", "schema mismatch");
        assertEquals("OUT-001", e.code());
        OutputException withCause = new OutputException("OUT-002", "write failed", new RuntimeException("io"));
        assertEquals("OUT-002", withCause.code());
        assertNotNull(withCause.getCause());
        assertTrue(e.getMessage().contains("OUT-001"));
    }

    @Test
    @DisplayName("SimException：错误码可读、支持 cause")
    void simException() {
        SimException e = new SimException("SIM-002", "exit already closed");
        assertEquals("SIM-002", e.code());
        SimException withCause = new SimException("MOD-003", "boom", new RuntimeException("x"));
        assertEquals("MOD-003", withCause.code());
        assertNotNull(withCause.getCause());
    }

    @Test
    @DisplayName("ConfigException：带 path 的渲染格式")
    void configExceptionWithPath() {
        ConfigException e = new ConfigException("CFG-001", "$.facilities[0]", "bad type");
        assertEquals("CFG-001", e.code());
        assertEquals("$.facilities[0]", e.path());
        assertEquals("[CFG-001] $.facilities[0]: bad type", e.render());
    }

    @Test
    @DisplayName("ConfigException：无 path 的渲染格式")
    void configExceptionNoPath() {
        ConfigException e = new ConfigException("CFG-008", "magnitude must be > 0");
        assertEquals("[CFG-008] magnitude must be > 0", e.render());
        assertNull(e.path());
    }

    @Test
    @DisplayName("AnalysisException：错误码与渲染 CODE: message")
    void analysisException() {
        AnalysisException e = new AnalysisException("CMP-001", "incomparable");
        assertEquals("CMP-001", e.getCode());
        assertEquals("CMP-001: incomparable", e.render());
    }
}
