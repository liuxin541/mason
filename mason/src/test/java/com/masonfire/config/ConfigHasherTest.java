package com.masonfire.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** §7.2 configHash / inputHash 的规范化哈希口径。 */
class ConfigHasherTest {

    @Test
    @DisplayName("AC-06-03 规范化：对象键排序、去空白")
    void canonicalizeSortsKeys() throws Exception {
        assertEquals("{\"a\":1,\"b\":2}", ConfigHasher.canonicalize(" { \"b\" : 2, \"a\" : 1 } "));
        assertEquals("{\"a\":[1,2],\"b\":true}", ConfigHasher.canonicalize("{\"b\":true,\"a\":[1,2]}"));
    }

    @Test
    @DisplayName("AC-06-03 空/同内容哈希一致，异内容哈希不同")
    void hashConsistency() {
        String h1 = ConfigHasher.sha256("abc");
        String h2 = ConfigHasher.sha256("abc");
        assertEquals(h1, h2);
        assertEquals(64, h1.length());
        assertTrue(h1.matches("[0-9a-f]{64}"));
        assertNotEquals(h1, ConfigHasher.sha256("abd"));
    }

    @Test
    @DisplayName("SHA-256 已知向量：abc")
    void knownVector() {
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                ConfigHasher.sha256("abc"));
    }

    @Test
    @DisplayName("转义字符串与 null 的规范化")
    void escapeAndNull() throws Exception {
        assertEquals("{\"s\":\"a\\\"b\\\\c\\n\"}", ConfigHasher.canonicalize("{\"s\":\"a\\\"b\\\\c\\n\"}"));
        assertEquals("null", ConfigHasher.canonicalize("null"));
    }
}
