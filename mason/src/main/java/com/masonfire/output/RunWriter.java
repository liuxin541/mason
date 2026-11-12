package com.masonfire.output;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.networknt.schema.JsonSchema;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SpecVersion;
import com.networknt.schema.ValidationMessage;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * FR-09 / §7.4 OutputSpec 组装与校验。
 *
 * <p>写出 runDir 下的 manifest.json / trajectory.jsonl / events.jsonl /
 * metrics.json / output.json，并在写盘前用冻结的
 * {@code output-spec.schema.json} 校验整个 OutputSpec 对象；
 * 校验失败抛 OUT-001，结果标记不可用（AC-09-03）。
 */
public final class RunWriter {

    private static final String SPEC_RESOURCE = "/spec/output-spec.schema.json";

    private final ObjectMapper mapper = new ObjectMapper();
    private final Path runDir;
    private final String manifestId;
    private final List<Map<String, Object>> events = new ArrayList<Map<String, Object>>();
    private final Map<String, Object> metrics = new LinkedHashMap<String, Object>();

    public RunWriter(Path runDir, String manifestId) {
        this.runDir = runDir;
        this.manifestId = manifestId;
        // M1：无 Agent 模块，指标不可用，按 OutputSpec 标记 incomplete
        metrics.put("evac_completion_time", null);
        metrics.put("exit_flow", new LinkedHashMap<String, Object>());
        metrics.put("congestion_density", new LinkedHashMap<String, Object>());
        metrics.put("smoke_exposure", new LinkedHashMap<String, Object>());
        metrics.put("reroute_count", new LinkedHashMap<String, Object>());
        metrics.put("facility_usage", new LinkedHashMap<String, Object>());
        metrics.put("rescue_arrival_time", null);
        metrics.put("incapacitated_count", 0);
        metrics.put("stuck_agent_count", 0);
        metrics.put("avg_waiting_steps", 0.0);
        metrics.put("incomplete", true);
    }

    /** 追加一个事件（§7.4 事件类型枚举）。 */
    public void addEvent(String eventType, int step, double time, Map<String, Object> extras) {
        Map<String, Object> row = new LinkedHashMap<String, Object>();
        row.put("eventType", eventType);
        row.put("step", step);
        row.put("time", time);
        if (extras != null) {
            row.putAll(extras);
        }
        events.add(row);
    }

    public void putMetric(String name, Object value) {
        metrics.put(name, value);
    }

    /** 组装完整 OutputSpec 对象（trajectory 在 M1 为空数组）。 */
    public ObjectNode buildOutputSpec(RunManifest manifest, JsonNode trajectoryRows) {
        ObjectMapper m = new ObjectMapper();
        ObjectNode root = m.createObjectNode();
        root.set("runManifest", m.valueToTree(manifest));
        ArrayNode traj = root.putArray("trajectory");
        if (trajectoryRows != null) {
            for (JsonNode row : trajectoryRows) {
                traj.add(row);
            }
        }
        root.set("events", m.valueToTree(events));
        root.set("metrics", m.valueToTree(metrics));
        return root;
    }

    /** 用冻结 Schema 校验 OutputSpec；失败抛 OUT-001。 */
    public void validate(ObjectNode outputSpec) {
        try {
            InputStream in = RunWriter.class.getResourceAsStream(SPEC_RESOURCE);
            if (in == null) {
                throw new OutputException("OUT-001", "output spec resource missing: " + SPEC_RESOURCE);
            }
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) {
                bos.write(buf, 0, n);
            }
            in.close();
            JsonSchema schema = JsonSchemaFactory
                    .getInstance(SpecVersion.VersionFlag.V7)
                    .getSchema(new String(bos.toByteArray(), StandardCharsets.UTF_8));
            Set<ValidationMessage> errors = schema.validate(outputSpec);
            if (errors != null && !errors.isEmpty()) {
                StringBuilder sb = new StringBuilder("OutputSpec schema validation failed: ");
                int i = 0;
                for (ValidationMessage msg : errors) {
                    if (i++ > 0) {
                        sb.append("; ");
                    }
                    sb.append(msg.getMessage());
                }
                throw new OutputException("OUT-001", sb.toString());
            }
        } catch (OutputException e) {
            throw e;
        } catch (IOException e) {
            throw new OutputException("OUT-001", "cannot read output spec: " + e.getMessage(), e);
        }
    }

    /** 写出所有产物；返回 output.json 路径。 */
    public Path writeAll(RunManifest manifest, JsonNode trajectoryRows) throws Exception {
        ObjectNode spec = buildOutputSpec(manifest, trajectoryRows);
        validate(spec);
        Files.createDirectories(runDir);

        ObjectMapper pretty = new ObjectMapper();
        pretty.enable(SerializationFeature.INDENT_OUTPUT);
        manifest.write(runDir.resolve("manifest.json"));
        pretty.writeValue(runDir.resolve("output.json").toFile(), spec);
        pretty.writeValue(runDir.resolve("metrics.json").toFile(), metrics);

        StringBuilder ev = new StringBuilder();
        for (Map<String, Object> row : events) {
            ev.append(mapper.writeValueAsString(row)).append('\n');
        }
        Files.write(runDir.resolve("events.jsonl"), ev.toString().getBytes(StandardCharsets.UTF_8));
        return runDir.resolve("output.json");
    }

    public List<Map<String, Object>> events() {
        return events;
    }

    public Map<String, Object> metrics() {
        return metrics;
    }

    public String manifestId() {
        return manifestId;
    }
}
