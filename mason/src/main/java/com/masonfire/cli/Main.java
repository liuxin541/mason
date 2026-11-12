package com.masonfire.cli;

import com.masonfire.config.ConfigException;
import com.masonfire.config.ConfigLoader;
import com.masonfire.config.ScenarioConfig;
import com.masonfire.core.SimContext;
import com.masonfire.core.SimEngine;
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
 * M1 CLI（PRD-PROD v2.6 §17 picocli 4.7+）。
 *
 * <pre>
 * java -cp "target/classes;target/dependency/*" com.masonfire.cli.Main \
 *      --config scenarios/m1/m1-smoke-basic.json --out runs --tag r1
 * </pre>
 */
@Command(name = "masonfire", mixinStandardHelpOptions = true, version = "masonfire 0.1.0-M1",
        description = "MASON M1 environment-closure simulator (V0.1 / PRD-PROD v2.6)")
public final class Main implements Callable<Integer> {

    private static final Logger LOG = LoggerFactory.getLogger(Main.class);

    @Option(names = {"-c", "--config"}, required = true,
            description = "ScenarioConfig JSON path (schema: docs/spec/scenario-config.schema.json)")
    private Path config;

    @Option(names = {"-o", "--out"}, description = "output root directory (default: runs)")
    private Path out = Paths.get("runs");

    @Option(names = {"--tag"}, description = "optional run tag appended to manifestId")
    private String tag = "";

    @Option(names = {"--schema"}, description = "override scenario-config schema (review/audit)")
    private Path schema;

    @Override
    public Integer call() {
        try {
            ConfigLoader loader = schema == null ? new ConfigLoader() : new ConfigLoader(schema);
            ScenarioConfig cfg = loader.load(config);
            for (String w : loader.warnings()) {
                LOG.warn("{}", w);
            }

            try (SimContext ctx = new SimContext(cfg, out, tag)) {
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
                if (manifest.exitCode != 0) {
                    return manifest.exitCode;
                }
            }
            return 0;
        } catch (ConfigException e) {
            System.err.println(e.render());
            LOG.error("{}", e.render());
            return 2;
        } catch (Exception e) {
            System.err.println("SIM-002 unexpected failure: " + e.getMessage());
            LOG.error("unexpected failure", e);
            return 1;
        }
    }

    public static void main(String[] args) {
        int code = new CommandLine(new Main()).execute(args);
        System.exit(code);
    }
}
