package com.masonfire.output;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * PRD-PROD v2.6 §7.4 / OutputSpec 轨迹写出。
 *
 * <p>M1 不含 Agent 模块（FR-07/07b 挂账 V0.2），因此只写 header + 空轨迹；
 * 一旦 AgentModule 接入，{@link #writeRow} 即按 §7.4 全字段输出，Agent 字段
 * 不再填 null（Schema 的 trajectory items 为 additionalProperties=false，
 * 且 state/velocity/cell 等字段不允许 null）。
 */
public final class TrajectoryWriter implements AutoCloseable {

    private final ObjectMapper mapper = new ObjectMapper();
    private final BufferedWriter writer;
    private final String manifestId;
    private int rowCount;

    public TrajectoryWriter(Path runDir, String manifestId) throws IOException {
        this.manifestId = manifestId;
        Files.createDirectories(runDir);
        this.writer = Files.newBufferedWriter(runDir.resolve("trajectory.jsonl"), StandardCharsets.UTF_8);
        writeHeader(runDir);
    }

    /** header 单独成文件，不污染 JSON Lines 轨迹流。 */
    private void writeHeader(Path runDir) throws IOException {
        Map<String, Object> header = new LinkedHashMap<String, Object>();
        header.put("manifestId", manifestId);
        header.put("spec", "output-spec.schema.json#/properties/trajectory/items");
        header.put("columns", new String[]{
                "manifestId", "step", "time", "agentId", "cell", "velocity",
                "state", "smokeExposure", "facing"
        });
        header.put("spatialModel", "grid2d");
        header.put("note", "§7.4 streaming archive of output.json#/trajectory (same sampled frames).");
        Files.write(runDir.resolve("trajectory.header.json"), mapper.writeValueAsBytes(header));
    }

    /**
     * 输出一行轨迹（JSON Lines）。
     */
    public void writeRow(int step, double time, String agentId, int[] cell,
                         double[] velocity, String state, double smokeExposure, int facing)
            throws IOException {
        Map<String, Object> row = new LinkedHashMap<String, Object>();
        row.put("manifestId", manifestId);
        row.put("step", step);
        row.put("time", time);
        row.put("agentId", agentId);
        row.put("cell", cell);
        row.put("velocity", velocity);
        row.put("state", state);
        row.put("smokeExposure", smokeExposure);
        row.put("facing", facing);
        writer.write(mapper.writeValueAsString(row));
        writer.newLine();
        rowCount++;
    }

    /**
     * 批量写出既有轨迹节点。
     *
     * <p>与 {@code output.json#/trajectory} 同源（同一批采样帧），保证流式存档与
     * 组合载体逐行等价，避免两套轨迹漂移。§7.6 「jsonl 为流式存档」。
     */
    public void writeRows(Iterable<com.fasterxml.jackson.databind.JsonNode> rows) throws IOException {
        if (rows == null) {
            return;
        }
        for (com.fasterxml.jackson.databind.JsonNode row : rows) {
            if (row == null) {
                continue;
            }
            writer.write(mapper.writeValueAsString(row));
            writer.newLine();
            rowCount++;
        }
        // 批量写入后立即落盘：保证文件在进程异常退出前也可被外部读取
        writer.flush();
    }

    public int rowCount() {
        return rowCount;
    }

    @Override
    public void close() throws IOException {
        writer.close();
    }
}
