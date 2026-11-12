package com.masonfire.config;

import com.masonfire.TestFixtures;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * FR-16 设施干预配置：到达时间/容量可配置、非法配置拒绝（AC-16-02）、配置哈希纳入设施（AC-16-03）。
 *
 * <p>同时覆盖 FR-13 AC-13-05 的配置层单位白名单校验。
 */
class FacilityConfigTest {

    private static String withFacilities(String facilitiesJson) {
        return TestFixtures.minimalJson().replace("\"outputs\"",
                "\"facilities\": " + facilitiesJson + ",\n  \"outputs\"");
    }

    @Test
    @DisplayName("AC-16-01: 设施到达时间/容量/效果字段可配置并正确绑定")
    void facilityFieldsAreBound() throws Exception {
        ScenarioConfig cfg = TestFixtures.fromJson(withFacilities(
                "[{\"type\": \"window\", \"facilityId\": \"w1\", \"cell\": [5,5],"
                        + " \"capacity\": 2.0, \"magnitude\": 1.5, \"magnitudeUnit\": \"m\","
                        + " \"range\": 0, \"activationTime\": 3.0, \"breachSeconds\": 2.0}]"));
        assertEquals(1, cfg.facilities.size());
        ScenarioConfig.Facility f = cfg.facilities.get(0);
        assertEquals("w1", f.facilityId);
        assertEquals(2.0, f.capacity, 1e-9);
        assertEquals(1.5, f.magnitude, 1e-9);
        assertEquals("m", f.magnitudeUnit);
        assertEquals(3.0, f.activationTime, 1e-9);
        assertEquals(2.0, f.breachSeconds, 1e-9);
    }

    @Test
    @DisplayName("AC-16-02: 容量为负 → CFG-008")
    void negativeCapacityRejected() {
        ConfigException e = assertThrows(ConfigException.class, () -> TestFixtures.fromJson(withFacilities(
                "[{\"type\": \"hydrant\", \"facilityId\": \"h1\", \"cell\": [5,5], \"capacity\": -1}]")));
        assertEquals("CFG-008", e.code());
    }

    @Test
    @DisplayName("AC-16-02: 未知设施类型 → CFG-001")
    void unknownFacilityTypeRejected() {
        ConfigException e = assertThrows(ConfigException.class, () -> TestFixtures.fromJson(withFacilities(
                "[{\"type\": \"sprinkler\", \"facilityId\": \"s1\", \"cell\": [5,5]}]")));
        assertEquals("CFG-001", e.code());
    }

    @Test
    @DisplayName("AC-16-02: facilityId 重复 → CFG-001")
    void duplicateFacilityIdRejected() {
        ConfigException e = assertThrows(ConfigException.class, () -> TestFixtures.fromJson(withFacilities(
                "[{\"type\": \"hydrant\", \"facilityId\": \"dup\", \"cell\": [5,5]},"
                        + " {\"type\": \"window\", \"facilityId\": \"dup\", \"cell\": [4,4]}]")));
        assertEquals("CFG-001", e.code());
    }

    @Test
    @DisplayName("AC-13-05: extinguish 的 magnitudeUnit 非 kW → CFG-008")
    void unitWhitelistEnforcedAtLoad() {
        ConfigException e = assertThrows(ConfigException.class, () -> TestFixtures.fromJson(withFacilities(
                "[{\"type\": \"hydrant\", \"facilityId\": \"h1\", \"cell\": [5,5],"
                        + " \"magnitude\": 10, \"magnitudeUnit\": \"person_per_s\"}]")));
        assertEquals("CFG-008", e.code());
    }

    @Test
    @DisplayName("AC-16-03: 设施配置变化改变 configHash，相同配置哈希一致")
    void configHashCoversFacilities() throws Exception {
        String a = withFacilities("[{\"type\": \"window\", \"facilityId\": \"w1\", \"cell\": [5,5],"
                + " \"magnitude\": 1.5, \"magnitudeUnit\": \"m\", \"activationTime\": 1.0}]");
        String b = withFacilities("[{\"type\": \"window\", \"facilityId\": \"w1\", \"cell\": [5,5],"
                + " \"magnitude\": 1.5, \"magnitudeUnit\": \"m\", \"activationTime\": 2.0}]");

        ScenarioConfig ca1 = TestFixtures.fromJson(a);
        ScenarioConfig ca2 = TestFixtures.fromJson(a);
        ScenarioConfig cb = TestFixtures.fromJson(b);

        assertNotNull(ca1.configHash);
        assertEquals(ca1.configHash, ca2.configHash, "相同配置必须同哈希");
        assertNotEquals(ca1.configHash, cb.configHash, "设施字段变化必须反映到 configHash");
        assertTrue(ca1.configHash.matches("[0-9a-f]{16,64}"));
    }
}
