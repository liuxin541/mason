package com.masonfire.output;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * PRD-PROD v2.6 §7.2 / docs/spec/output-spec.schema.json 的 runManifest 对象。
 *
 * <p>字段集合与冻结 Schema 一一对应且 additionalProperties=false；
 * 无 manifest 的结果不可用于对比实验（§7.2）。
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class RunManifest {

    public String manifestId;
    public String projectVersion;
    public String gitCommit;
    public String masonVersion;
    public String javaVersion;
    public List<String> jvmArgs = new ArrayList<String>();
    public String os;
    public String depsHash;
    public String spatialModel = "grid2d";
    public String scheduler = "deterministic-fixed-step";
    public String configHash;
    public String inputHash;
    public int seed;
    public String spawnMode;
    public int spawnSeed;
    /** ε_metric = 0.1%（Schema const 0.001）。 */
    public double epsMetric = 0.001;
    public String agentModuleId;
    public String agentModuleVersion;
    public String simulationStatus;   // complete / timeout / aborted
    public String terminationReason; // all_terminal / max_steps / max_time / empty_scenario / sim_error
    public int finalStep;
    public double finalTime;
    public String startTime;
    public String endTime;
    public int exitCode;
    /** FR-14 AC-14-07：初始启用出口数（动态出口变更前的基线）。 */
    public Integer exitCountInitial;
    /** FR-14 AC-14-07：结束时启用出口数；与 initial 不同表示发生动态出口变更。 */
    public Integer exitCountFinal;
    /** FR-20：最终帧实际生效的渲染质量档位（经自动降档后）。 */
    public String renderAppliedQuality;
    /** FR-20：最终帧实际生效的像素尺度（基础档位 × 像素比，经自动降档）。 */
    public Integer renderScale;
    public List<String> errorCodes = new ArrayList<String>();
    /**
     * V1.1：出口通行语义自描述（docs/spec/output-spec.schema.json 的 {@code exitFlow}）。
     *
     * <p>字段缺失等同 V1.0 语义（{@code capacity-gated}）；V1.1 起每次运行都写入，
     * 使新旧记录在数值含义不同时仍可区分，避免把两套语义的指标混在一张表里。
     */
    public ExitFlow exitFlow;

    /** 出口通行语义；{@code model} 只有两种取值，与 Schema 枚举一一对应。 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class ExitFlow {
        public static final String FLOW_RATE = "flow-rate";
        public static final String CAPACITY_GATED = "capacity-gated";

        public boolean enabled;
        public String model = CAPACITY_GATED;
        /** 比流量（人/(m·s)）；仅 {@code flow-rate} 时有意义。 */
        public Double specificFlow;

        public static ExitFlow of(boolean active, double specificFlow) {
            ExitFlow f = new ExitFlow();
            f.enabled = active;
            f.model = active ? FLOW_RATE : CAPACITY_GATED;
            f.specificFlow = active ? Double.valueOf(specificFlow) : null;
            return f;
        }
    }

    /** 写 manifest.json（UTF-8，缩进两空格）。 */
    public void write(Path path) throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        mapper.enable(SerializationFeature.INDENT_OUTPUT);
        Files.createDirectories(path.getParent());
        Files.write(path, mapper.writeValueAsBytes(this));
    }
}
