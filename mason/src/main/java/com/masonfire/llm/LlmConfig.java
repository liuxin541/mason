package com.masonfire.llm;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;

/**
 * LLM 接入配置（V1.3）：环境变量优先，其次读本地配置文件，**不入库、不进 manifest**。
 *
 * <p>本地配置文件默认查找顺序（第一个存在且可读的文件生效）：
 * <ol>
 *   <li>系统属性 {@code -Dmason.llm.config=<path>}</li>
 *   <li>环境变量 {@code MASON_LLM_CONFIG}</li>
 *   <li>工作目录下 {@code config/llm.properties}</li>
 *   <li>工作目录下 {@code mason/config/llm.properties}</li>
 *   <li>{@code $HOME/.mason/llm.properties}</li>
 * </ol>
 * 文件为 Java properties 格式（UTF-8），键名：{@code apiKey} / {@code baseUrl} / {@code model} /
 * {@code timeoutMs} / {@code maxCalls}。环境变量与文件同时存在时环境变量优先（便于 CI 覆盖）。
 *
 * <table border="1">
 *   <caption>环境变量</caption>
 *   <tr><th>变量</th><th>默认</th><th>含义</th></tr>
 *   <tr><td>{@code MASON_LLM_API_KEY}</td><td>（空）</td><td>API key；为空或 {@code off} 时整个 LLM 层关闭</td></tr>
 *   <tr><td>{@code MASON_LLM_BASE_URL}</td><td>{@code https://api.siliconflow.cn/v1}</td><td>OpenAI 兼容 base（拼 {@code /chat/completions}）</td></tr>
 *   <tr><td>{@code MASON_LLM_MODEL}</td><td>{@code Qwen/Qwen2.5-7B-Instruct}</td><td>模型 id（默认选非思考型小模型：低时延、JSON 稳定）</td></tr>
 *   <tr><td>{@code MASON_LLM_TIMEOUT_MS}</td><td>{@code 15000}</td><td>单次调用超时</td></tr>
 *   <tr><td>{@code MASON_LLM_MAX_CALLS}</td><td>{@code 200}</td><td>单进程（单 run）调用总预算，超出后调用方应停止发起</td></tr>
 * </table>
 */
public final class LlmConfig {

    public static final String ENV_API_KEY = "MASON_LLM_API_KEY";
    public static final String ENV_BASE_URL = "MASON_LLM_BASE_URL";
    public static final String ENV_MODEL = "MASON_LLM_MODEL";
    public static final String ENV_TIMEOUT_MS = "MASON_LLM_TIMEOUT_MS";
    public static final String ENV_MAX_CALLS = "MASON_LLM_MAX_CALLS";
    public static final String ENV_CONFIG = "MASON_LLM_CONFIG";
    public static final String PROP_CONFIG = "mason.llm.config";
    public static final String CONFIG_REL_PATH = "config/llm.properties";

    public static final String DEFAULT_BASE_URL = "https://api.siliconflow.cn/v1";
    public static final String DEFAULT_MODEL = "Qwen/Qwen2.5-7B-Instruct";
    public static final int DEFAULT_TIMEOUT_MS = 15000;
    public static final int DEFAULT_MAX_CALLS = 200;

    public final String apiKey;
    public final String baseUrl;
    public final String model;
    public final int timeoutMs;
    public final int maxCalls;
    /** 实际命中的本地配置文件路径；未使用文件时为空串。 */
    public final String configSource;

    public LlmConfig(String apiKey, String baseUrl, String model, int timeoutMs, int maxCalls) {
        this(apiKey, baseUrl, model, timeoutMs, maxCalls, "");
    }

    public LlmConfig(String apiKey, String baseUrl, String model, int timeoutMs, int maxCalls,
                     String configSource) {
        this.apiKey = apiKey == null ? "" : apiKey.trim();
        this.baseUrl = trimTrailingSlash(baseUrl == null || baseUrl.trim().isEmpty() ? DEFAULT_BASE_URL : baseUrl.trim());
        this.model = (model == null || model.trim().isEmpty()) ? DEFAULT_MODEL : model.trim();
        this.timeoutMs = timeoutMs > 0 ? timeoutMs : DEFAULT_TIMEOUT_MS;
        this.maxCalls = maxCalls > 0 ? maxCalls : DEFAULT_MAX_CALLS;
        this.configSource = configSource == null ? "" : configSource;
    }

    /** 运行期入口：环境变量优先，其次本地配置文件（config/llm.properties 等）。 */
    public static LlmConfig fromEnv() {
        Map<String, String> merged = new HashMap<String, String>(System.getenv());
        File cfgFile = resolveConfigFile();
        String source = "";
        if (cfgFile != null) {
            Properties p = loadProperties(cfgFile);
            if (p != null) {
                source = cfgFile.getPath();
                applyIfAbsent(merged, ENV_API_KEY, prop(p, "apiKey", "api_key"));
                applyIfAbsent(merged, ENV_BASE_URL, prop(p, "baseUrl", "base_url"));
                applyIfAbsent(merged, ENV_MODEL, prop(p, "model", "model"));
                applyIfAbsent(merged, ENV_TIMEOUT_MS, prop(p, "timeoutMs", "timeout_ms"));
                applyIfAbsent(merged, ENV_MAX_CALLS, prop(p, "maxCalls", "max_calls"));
            }
        }
        LlmConfig base = from(merged);
        return new LlmConfig(base.apiKey, base.baseUrl, base.model, base.timeoutMs, base.maxCalls, source);
    }

    /** 纯映射解析（测试/嵌入用，不读配置文件）。 */
    public static LlmConfig from(Map<String, String> env) {
        String key = env.get(ENV_API_KEY);
        String baseUrl = env.get(ENV_BASE_URL);
        String model = env.get(ENV_MODEL);
        int timeout = parseInt(env.get(ENV_TIMEOUT_MS), DEFAULT_TIMEOUT_MS);
        int maxCalls = parseInt(env.get(ENV_MAX_CALLS), DEFAULT_MAX_CALLS);
        return new LlmConfig(key, baseUrl, model, timeout, maxCalls);
    }

    /** 查找第一个存在的本地配置文件；找不到返回 null。 */
    public static File resolveConfigFile() {
        String sp = System.getProperty(PROP_CONFIG);
        if (sp != null && !sp.trim().isEmpty()) {
            File f = new File(sp.trim());
            if (f.isFile()) {
                return f;
            }
        }
        String envPath = System.getenv(ENV_CONFIG);
        if (envPath != null && !envPath.trim().isEmpty()) {
            File f = new File(envPath.trim());
            if (f.isFile()) {
                return f;
            }
        }
        File c1 = new File(CONFIG_REL_PATH);
        if (c1.isFile()) {
            return c1;
        }
        File c2 = new File("mason", CONFIG_REL_PATH);
        if (c2.isFile()) {
            return c2;
        }
        File c4 = new File("..", CONFIG_REL_PATH);
        if (c4.isFile()) {
            return c4;
        }
        String home = System.getProperty("user.home");
        if (home != null && !home.trim().isEmpty()) {
            File c3 = new File(new File(home, ".mason"), "llm.properties");
            if (c3.isFile()) {
                return c3;
            }
        }
        return null;
    }

    private static Properties loadProperties(File f) {
        Properties p = new Properties();
        Reader reader = null;
        try {
            reader = new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8);
            p.load(reader);
            return p;
        } catch (IOException e) {
            return null;
        } finally {
            if (reader != null) {
                try {
                    reader.close();
                } catch (IOException ignored) {
                    // ignore
                }
            }
        }
    }

    private static void applyIfAbsent(Map<String, String> env, String key, String value) {
        if (value == null || value.trim().isEmpty()) {
            return;
        }
        String cur = env.get(key);
        if (cur == null || cur.trim().isEmpty()) {
            env.put(key, value.trim());
        }
    }

    private static String prop(Properties p, String primary, String alias) {
        String v = p.getProperty(primary);
        if (v == null || v.trim().isEmpty()) {
            v = p.getProperty(alias);
        }
        return v;
    }

    /** 是否启用：key 非空且不是 {@code off}。 */
    public boolean enabled() {
        return !apiKey.isEmpty() && !"off".equalsIgnoreCase(apiKey);
    }

    public String endpoint() {
        return baseUrl + "/chat/completions";
    }

    /** 面板/日志用：只暴露 key 是否已配置，不暴露内容。 */
    public String describe() {
        return "model=" + model + " base=" + baseUrl + " timeoutMs=" + timeoutMs
                + " maxCalls=" + maxCalls + " key=" + (enabled() ? "set" : "unset")
                + (configSource.isEmpty() ? "" : " config=" + configSource);
    }

    private static String trimTrailingSlash(String s) {
        int end = s.length();
        while (end > 0 && s.charAt(end - 1) == '/') {
            end--;
        }
        return s.substring(0, end);
    }

    private static int parseInt(String s, int def) {
        if (s == null || s.trim().isEmpty()) {
            return def;
        }
        try {
            return Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }
}