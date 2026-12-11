package com.masonfire.cli;

import com.masonfire.analysis.AnalysisException;
import com.masonfire.analysis.CompareReport;
import com.masonfire.config.ConfigException;
import com.masonfire.config.ConfigLoader;
import com.masonfire.config.ScenarioConfig;
import com.masonfire.core.SimContext;
import com.masonfire.core.SimEngine;
import com.masonfire.experiment.SweepRunner;
import com.masonfire.output.RunManifest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.concurrent.Callable;

/**
 * CLI（PRD-PROD v2.6 §17 picocli 4.7+）。
 *
 * <pre>
 * # 单次运行
 * java -cp "target/classes;target/dependency/*" com.masonfire.cli.Main \
 *      --config scenarios/m1/m1-smoke-basic.json --out runs --tag r1
 * # 参数扫描（FR-12）
 * java ... Main --sweep scenarios/sweep-example.json --out runs
 * # 干预效果对比报告（FR-17）
 * java ... Main --compare-a runs/a/output.json --compare-b runs/b/output.json \
 *      --compare-out runs/compare.json
 * </pre>
 *
 * <p>退出码：0 成功；1 仿真内部异常（SIM-002）；2 配置非法；3 扫描部分失败（结果已保留）。
 */
@Command(name = "masonfire", mixinStandardHelpOptions = true, version = "masonfire 0.3.2",
        description = "MASON fire-evacuation simulator (V0.3 / PRD-PROD v2.6)")
public final class Main implements Callable<Integer> {

    private static final Logger LOG = LoggerFactory.getLogger(Main.class);

    @Option(names = {"-c", "--config"},
            description = "ScenarioConfig JSON path (schema: docs/spec/scenario-config.schema.json)")
    private Path config;

    @Option(names = {"-o", "--out"}, description = "output root directory (default: runs)")
    private Path out = Paths.get("runs");

    @Option(names = {"--tag"}, description = "optional run tag appended to manifestId")
    private String tag = "";

    @Option(names = {"--schema"}, description = "override scenario-config schema (review/audit)")
    private Path schema;

    @Option(names = {"--sweep"}, description = "FR-12 parameter sweep description JSON (batch experiments)")
    private Path sweep;

    @Option(names = {"--compare-a"}, description = "FR-17 baseline output.json (e.g. without facilities)")
    private Path compareA;

    @Option(names = {"--compare-b"}, description = "FR-17 comparison output.json (e.g. with facilities)")
    private Path compareB;

    @Option(names = {"--compare-out"}, description = "FR-17 report output path")
    private Path compareOut;

    @Override
    public Integer call() {
        try {
            if (sweep != null) {
                return runSweep();
            }
            if (compareA != null || compareB != null) {
                return runCompare();
            }
            if (config == null) {
                System.err.println("CFG-001: --config is required (or use --sweep / --compare-a,b)");
                return 2;
            }
            return runSingle();
        } catch (ConfigException e) {
            System.err.println(e.render());
            LOG.error("{}", e.render());
            return 2;
        } catch (AnalysisException e) {
            System.err.println(e.render());
            LOG.error("{}", e.render());
            return 2;
        } catch (Exception e) {
            System.err.println("SIM-002 unexpected failure: " + e.getMessage());
            LOG.error("unexpected failure", e);
            return 1;
        }
    }

    private Integer runSingle() throws Exception {
        ConfigLoader loader = schema == null ? new ConfigLoader() : new ConfigLoader(schema);
        ScenarioConfig cfg = loader.load(config);
        for (String w : loader.warnings()) {
            LOG.warn("{}", w);
        }
        try (SimContext ctx = com.masonfire.app.Bootstrap.create(cfg, out, tag)) {
            SimEngine engine = new SimEngine(ctx);
            RunManifest manifest = engine.run();
            LOG.info("scenario={} manifest={} status={} reason={} steps={} digest={}",
                    cfg.scenarioId, manifest.manifestId, manifest.simulationStatus,
                    manifest.terminationReason, manifest.finalStep, engine.environmentDigest());
            System.out.println("manifestId=" + manifest.manifestId);
            System.out.println("status=" + manifest.simulationStatus);
            System.out.println("reason=" + manifest.terminationReason);
            System.out.println("finalStep=" + manifest.finalStep);
            System.out.println("finalTime=" + manifest.finalTime);
            System.out.println("configHash=" + manifest.configHash);
            System.out.println("environmentDigest=" + engine.environmentDigest());
            System.out.println("outputDir=" + ctx.runDir.toAbsolutePath());
            return manifest.exitCode != 0 ? manifest.exitCode : 0;
        }
    }

    /** FR-12：参数扫描；部分失败返回 3（成功结果已保留）。 */
    private Integer runSweep() throws Exception {
        SweepRunner.Outcome o = SweepRunner.run(sweep, out, Paths.get("logs"));
        System.out.println("sweepTotal=" + o.total);
        System.out.println("sweepSucceeded=" + o.succeeded.size());
        System.out.println("sweepFailed=" + o.failed.size());
        for (SweepRunner.Failure f : o.failed) {
            System.out.println("failed[" + f.index + "] " + f.errorCode + ": " + f.message);
        }
        System.out.println("sweepSummary=" + o.summaryPath.toAbsolutePath());
        return o.allSucceeded() ? 0 : 3;
    }

    /** FR-17：干预效果对比报告。 */
    private Integer runCompare() throws Exception {
        if (compareA == null || compareB == null) {
            System.err.println("CMP-001: both --compare-a and --compare-b are required");
            return 2;
        }
        Path outFile = compareOut != null ? compareOut : Paths.get("compare-report.json");
        CompareReport.write(compareA, compareB, outFile);
        System.out.println("compareReport=" + outFile.toAbsolutePath());
        return 0;
    }

    public static void main(String[] args) {
        // Windows 默认代码页会让中文错误码说明显示为乱码；统一按 UTF-8 输出
        try {
            System.setOut(new java.io.PrintStream(System.out, true, "UTF-8"));
            System.setErr(new java.io.PrintStream(System.err, true, "UTF-8"));
        } catch (java.io.UnsupportedEncodingException ignored) {
            // UTF-8 一定存在；保留默认流即可
        }
        int code = new CommandLine(new Main()).execute(args);
        System.exit(code);
    }
}
