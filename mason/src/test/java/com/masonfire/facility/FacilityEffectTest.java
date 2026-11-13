package com.masonfire.facility;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 设施效果值对象（docs/spec/facility-plugin.md §4）。
 * 此前 0% 覆盖——纯数据载体但被各插件频繁构造，需保证谓词与工厂正确。
 */
class FacilityEffectTest {

    @Test
    @DisplayName("构造与类型谓词：extinguish / escape / guide")
    void predicatesAndFields() {
        FacilityEffect e = new FacilityEffect("h1", "extinguish", 100.0, "kW", 3.0, true);
        assertEquals("h1", e.facilityId);
        assertEquals("extinguish", e.effectType);
        assertEquals(100.0, e.magnitude, 1e-9);
        assertEquals("kW", e.magnitudeUnit);
        assertEquals(3.0, e.range, 1e-9);
        assertTrue(e.active);

        assertTrue(e.isExtinguish());
        assertFalse(e.isEscape());
        assertFalse(e.isGuide());

        assertTrue(new FacilityEffect("w", "escape", 1.0, "m", 1.0, true).isEscape());
        assertFalse(new FacilityEffect("w", "escape", 1.0, "m", 1.0, true).isExtinguish());
        assertTrue(new FacilityEffect("r", "guide", 1.0, "person_per_s", 2.0, true).isGuide());
    }

    @Test
    @DisplayName("inactive 工厂：active=false、magnitude=0，满足 queryEffect 契约")
    void inactiveFactory() {
        FacilityEffect e = FacilityEffect.inactive("x", "close", null, 2.0);
        assertFalse(e.active);
        assertEquals(0.0, e.magnitude, 1e-9);
        assertEquals("x", e.facilityId);
        assertEquals("close", e.effectType);
        assertFalse(e.isExtinguish());
    }

    @Test
    @DisplayName("toString 含关键字段，便于日志诊断")
    void toStringContainsKeyFields() {
        String s = new FacilityEffect("h1", "extinguish", 100.0, "kW", 3.0, true).toString();
        assertTrue(s.contains("h1") && s.contains("extinguish") && s.contains("100.0")
                && s.contains("kW") && s.contains("range=3.0"));
    }
}
