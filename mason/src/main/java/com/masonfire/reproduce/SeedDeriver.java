package com.masonfire.reproduce;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * PRD-PROD v2.6 §6.2.14 随机种子派生（D-10 / AC-07-49 / TC-UT-043）。
 *
 * <p>实现与 PRD 中的代码片段逐字对应：输入固定为 {@code masterSeed + ":" + domain}，
 * SHA-256 摘要前 4 字节按 big-endian 解释为 int。SHA-256 与 ByteBuffer 的字节序
 * 均由 JDK 规范固定，因此同 masterSeed 在任何 JVM 上派生结果一致。
 *
 * <p>禁止改用 {@code String.hashCode()}、{@code ThreadLocalRandom} 或随机数种子
 * 的其他构造方式（§17 不引入清单一）。
 */
public final class SeedDeriver {

    /** Agent 初始位置 Fisher-Yates 洗牌。 */
    public static final String DOMAIN_SPAWN = "spawn";
    /** 行为层随机（当前不消耗，见 §6.2.14 派生域表）。 */
    public static final String DOMAIN_BEHAVIOR = "behavior";
    /** 随机 tie-break（当前不需要，全部用字典序）。 */
    public static final String DOMAIN_TIEBREAK = "tiebreak";

    private SeedDeriver() {
    }

    /** 按 PRD §6.2.14 派生域种子。 */
    public static int deriveSeed(int masterSeed, String domain) {
        if (domain == null || domain.length() == 0) {
            throw new IllegalArgumentException("domain must not be empty");
        }
        final byte[] digest;
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            String input = masterSeed + ":" + domain;
            digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            // SHA-256 是 JDK 规范强制实现，走到这里说明 JRE 不完整。
            throw new IllegalStateException("SHA-256 is required by the JDK", e);
        }
        return ByteBuffer.wrap(digest).getInt();
    }

    /** 派生 spawn 域种子；写入 RunManifest.spawnSeed。 */
    public static int spawnSeed(int masterSeed) {
        return deriveSeed(masterSeed, DOMAIN_SPAWN);
    }

    /**
     * {@code agents.spawnSeed} 可显式覆盖派生值（§7.1）；未配置时按域派生。
     * 该结果写入 manifest，保证 AC-07-50 / TC-RP-015 可回溯。
     */
    public static int spawnSeed(int masterSeed, Integer explicitSpawnSeed) {
        return explicitSpawnSeed == null ? spawnSeed(masterSeed) : explicitSpawnSeed.intValue();
    }
}
