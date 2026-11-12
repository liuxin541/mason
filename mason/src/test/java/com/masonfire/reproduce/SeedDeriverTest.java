package com.masonfire.reproduce;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** §6.2.14 / AC-07-49 / TC-UT-043 / AC-07-50 / TC-RP-015。 */
class SeedDeriverTest {

    @Test
    @DisplayName("TC-UT-043 deriveSeed = SHA-256(masterSeed:domain) 前 4 字节 big-endian")
    void deriveSeedBigEndian() {
        // 期望值由独立实现（Python hashlib + struct.unpack('>i')）预计算
        assertEquals(1713978519, SeedDeriver.deriveSeed(20261111, "spawn"));
        assertEquals(-1011669997, SeedDeriver.deriveSeed(12345, "spawn"));
        assertEquals(-1962461264, SeedDeriver.deriveSeed(0, "behavior"));
        assertEquals(425147551, SeedDeriver.deriveSeed(-7, "tiebreak"));
    }

    @Test
    @DisplayName("TC-RP-015 同 agents.seed 下 spawnSeed 100% 一致")
    void sameMasterSeedSameSpawnSeed() {
        int a = SeedDeriver.spawnSeed(20261111);
        int b = SeedDeriver.spawnSeed(20261111);
        assertEquals(a, b);
        assertEquals(1713978519, a);
    }

    @Test
    @DisplayName("AC-07-49 不同派生域必须得到不同种子")
    void domainsDiffer() {
        assertNotEquals(SeedDeriver.deriveSeed(42, "spawn"), SeedDeriver.deriveSeed(42, "behavior"));
        assertNotEquals(SeedDeriver.deriveSeed(42, "behavior"), SeedDeriver.deriveSeed(42, "tiebreak"));
    }

    @Test
    @DisplayName("AC-07-49 agents.spawnSeed 显式覆盖优先于派生")
    void explicitOverride() {
        assertEquals(999, SeedDeriver.spawnSeed(42, Integer.valueOf(999)));
        assertEquals(SeedDeriver.spawnSeed(42), SeedDeriver.spawnSeed(42, null));
    }

    @Test
    @DisplayName("AC-07-49 空派生域拒绝")
    void emptyDomainRejected() {
        assertThrows(IllegalArgumentException.class, () -> SeedDeriver.deriveSeed(1, ""));
        assertThrows(IllegalArgumentException.class, () -> SeedDeriver.deriveSeed(1, null));
    }
}
