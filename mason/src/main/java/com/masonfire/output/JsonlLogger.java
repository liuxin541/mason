package com.masonfire.output;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Random;

/**
 * PRD-PROD v2.6 §7.6 日志格式与脱敏。
 *
 * <p>格式 JSON Lines，每行一个对象；必含 timestamp / level / runId / module /
 * event / message，errorCode 可选；路径 {@code logs/run-{manifestId}.jsonl}；
 * ERROR 全量，INFO 按 {@code outputs.logInfoSampleRate} 采样（默认 1.0）。
 *
 * <p>脱敏：绝对路径只保留最后一级目录 + 文件名（例如
 * {@code /home/user/data/bim/a.ifc -> .../bim/a.ifc}）；凭据类字段值替换为 ***。
 */
public final class JsonlLogger implements AutoCloseable {

    private static final DateTimeFormatter TS =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

    private final ObjectMapper mapper = new ObjectMapper();
    private final BufferedWriter writer;
    private final String runId;
    private final double infoSampleRate;
    private final Random samplingRandom;

    public JsonlLogger(Path logDir, String runId, double infoSampleRate) throws IOException {
        this.runId = runId;
        this.infoSampleRate = Math.max(0.0, Math.min(1.0, infoSampleRate));
        this.samplingRandom = new Random(runId.hashCode());
        Files.createDirectories(logDir);
        Path file = logDir.resolve("run-" + runId + ".jsonl");
        this.writer = Files.newBufferedWriter(file, StandardCharsets.UTF_8);
    }

    public void debug(String module, String event, String message) {
        log("DEBUG", module, event, message, null);
    }

    public void info(String module, String event, String message) {
        log("INFO", module, event, message, null);
    }

    public void warn(String module, String event, String message) {
        log("WARN", module, event, message, null);
    }

    public void warn(String module, String event, String message, String errorCode) {
        log("WARN", module, event, message, errorCode);
    }

    public void error(String module, String event, String message, String errorCode) {
        log("ERROR", module, event, message, errorCode);
    }

    /** 结构化配置值日志：对绝对路径与凭据字段脱敏后写入 message。 */
    public void configValue(String module, String key, Object value) {
        String text = key + "=" + (isCredentialKey(key) ? "***" : sanitize(String.valueOf(value)));
        log("INFO", module, "config_value", text, null);
    }

    public synchronized void log(String level, String module, String event, String message, String errorCode) {
        if ("INFO".equals(level) && infoSampleRate < 1.0 && samplingRandom.nextDouble() >= infoSampleRate) {
            return;
        }
        Map<String, Object> row = new LinkedHashMap<String, Object>();
        row.put("timestamp", TS.format(OffsetDateTime.now()));
        row.put("level", level);
        row.put("runId", runId);
        row.put("module", module);
        row.put("event", event);
        row.put("message", sanitize(message));
        if (errorCode != null && errorCode.length() > 0) {
            row.put("errorCode", errorCode);
        }
        try {
            writer.write(mapper.writeValueAsString(row));
            writer.newLine();
            writer.flush();
        } catch (IOException e) {
            throw new IllegalStateException("OUT-002 failed to write jsonl log", e);
        }
    }

    /** 绝对路径 → 只保留最后两级；非路径原样返回。 */
    public static String sanitize(String text) {
        if (text == null) {
            return "";
        }
        String s = text.replace('\\', '/');
        boolean absolute = s.startsWith("/") || (s.length() >= 2 && s.charAt(1) == ':');
        if (!absolute) {
            return text;
        }
        String[] parts = s.split("/");
        String last = parts.length > 0 ? parts[parts.length - 1] : "";
        String secondLast = parts.length > 1 ? parts[parts.length - 2] : "";
        if (secondLast.length() == 0) {
            return ".../" + last;
        }
        return ".../" + secondLast + "/" + last;
    }

    private static boolean isCredentialKey(String key) {
        String k = key.toLowerCase();
        return k.contains("password") || k.contains("token")
                || k.contains("secret") || k.contains("credential");
    }

    @Override
    public void close() throws IOException {
        writer.close();
    }
}
