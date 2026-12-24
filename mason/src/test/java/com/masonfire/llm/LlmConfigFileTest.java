package com.masonfire.llm;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 本地配置文件（config/llm.properties）接入：不依赖环境变量也能启用 LLM。
 */
class LlmConfigFileTest {

    @Test
    void readsLocalPropertiesWhenEnvMissing(@TempDir Path tmp) throws IOException {
        Path file = tmp.resolve("llm.properties");
        Files.write(file, ("apiKey=file-key-123\n"
                + "baseUrl=https://api.siliconflow.cn/v1/\n"
                + "model=Qwen/Qwen2.5-7B-Instruct\n"
                + "timeoutMs=20000\n"
                + "maxCalls=50\n").getBytes(StandardCharsets.UTF_8));
        String oldProp = System.getProperty(LlmConfig.PROP_CONFIG);
        try {
            System.setProperty(LlmConfig.PROP_CONFIG, file.toString());
            LlmConfig cfg = LlmConfig.fromEnv();
            assertNotNull(LlmConfig.resolveConfigFile());
            assertEquals(file.toFile().getPath(), LlmConfig.resolveConfigFile().getPath());
            assertTrue(cfg.enabled());
            assertEquals("file-key-123", cfg.apiKey);
            assertEquals("https://api.siliconflow.cn/v1", cfg.baseUrl);
            assertEquals("Qwen/Qwen2.5-7B-Instruct", cfg.model);
            assertEquals(20000, cfg.timeoutMs);
            assertEquals(50, cfg.maxCalls);
            assertTrue(cfg.describe().contains("config="));
        } finally {
            if (oldProp == null) {
                System.clearProperty(LlmConfig.PROP_CONFIG);
            } else {
                System.setProperty(LlmConfig.PROP_CONFIG, oldProp);
            }
        }
    }
}