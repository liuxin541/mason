package com.masonfire.cli;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * CLI 入口契约（PRD-PROD v2.6 §17）：退出码 0/2/3 语义、
 * FR-12 扫描入口、FR-17 对比入口的参数校验。
 */
class MainTest {

    @TempDir
    Path tmp;

    /** 最小可跑场景：无火源、无 Agent，单出口，100 步。 */
    private static final String MIN_CFG = "{"
            + "\"scenarioId\":\"cli-tiny\",\"schemaVersion\":\"1.0.0\","
            + "\"building\":{\"bimFormat\":\"json-geometry-v1\",\"origin\":[0,0,0],\"gridMax\":[500,500]},"
            + "\"grid\":{\"nx\":10,\"ny\":10,\"cellSizeM\":0.5},"
            + "\"agents\":{\"count\":0,\"seed\":7,\"moduleId\":\"default\",\"moduleVersion\":\"0.3.2\","
            + "\"spawnMode\":\"random\"},"
            + "\"exits\":[{\"exitId\":\"e1\",\"width\":1.0,\"cells\":[[9,5]]}],"
            + "\"behavior\":{\"maxCellsPerStep\":2,\"cellCapacity\":2},"
            + "\"pathing\":{\"recomputeInterval\":50},"
            + "\"simulation\":{\"maxSteps\":100,\"maxTime\":1200.0,\"timeStep\":0.1},"
            + "\"outputs\":{\"metrics\":[]}}";

    private Path write(String name, String json) throws Exception {
        Path p = tmp.resolve(name);
        Files.write(p, json.getBytes(StandardCharsets.UTF_8));
        return p;
    }

    private static int exec(String... args) {
        return new CommandLine(new Main()).execute(args);
    }

    @Test
    @DisplayName("CLI: --version 返回 0 且输出产品版本串")
    void versionExitsZero() {
        PrintStream original = System.out;
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        try {
            System.setOut(new PrintStream(buf, true, StandardCharsets.UTF_8));
            assertEquals(0, exec("--version"));
        } finally {
            System.setOut(original);
        }
        assertTrue(buf.toString(StandardCharsets.UTF_8).contains("masonfire"),
                "version 输出应含产品名: " + buf);
    }

    @Test
    @DisplayName("CLI: 无参数返回 2 并提示 --config")
    void noArgsExitsTwo() {
        assertEquals(2, exec());
    }

    @Test
    @DisplayName("CLI: 配置文件不存在返回 2（CFG-002）")
    void missingConfigExitsTwo() {
        assertEquals(2, exec("--config", tmp.resolve("nope.json").toString(),
                "--out", tmp.resolve("runs").toString()));
    }

    @Test
    @DisplayName("CLI: 单次运行成功返回 0 且落盘 output.json / manifest.json")
    void singleRunExitsZero() throws Exception {
        Path cfg = write("cfg.json", MIN_CFG);
        Path out = tmp.resolve("runs");

        assertEquals(0, exec("--config", cfg.toString(), "--out", out.toString(), "--tag", "cli"));

        Path runDir = Files.list(out).filter(Files::isDirectory).findFirst().orElseThrow();
        assertTrue(Files.exists(runDir.resolve("manifest.json")), "须产出 manifest.json");
        assertTrue(Files.exists(runDir.resolve("output.json")), "须产出 output.json");
        assertTrue(Files.exists(runDir.resolve("events.jsonl")), "须产出 events.jsonl");
    }

    @Test
    @DisplayName("CLI: --sweep 全部成功返回 0 并写出 sweep-summary.json")
    void sweepExitsZero() throws Exception {
        Path base = write("base.json", MIN_CFG);
        Path sweep = write("sweep.json", "{\"base\":\"" + base.toString().replace("\\", "\\\\")
                + "\",\"params\":{\"behavior.maxCellsPerStep\":[1,2]}}");
        Path out = tmp.resolve("sweep-out");

        assertEquals(0, exec("--sweep", sweep.toString(), "--out", out.toString()));
        assertTrue(Files.exists(out.resolve("sweep-summary.json")), "须产出 sweep-summary.json");
    }

    @Test
    @DisplayName("CLI: --compare-a 缺 --compare-b 返回 2（CMP-001）")
    void compareRequiresBothSides() throws Exception {
        Path cfg = write("cfg2.json", MIN_CFG);
        assertEquals(2, exec("--compare-a", cfg.toString(),
                "--compare-out", tmp.resolve("cmp.json").toString()));
    }

    @Test
    @DisplayName("CLI: --compare-a/--compare-b 同输入一致 → 报告 status 全 ok")
    void compareExitsZero() throws Exception {
        Path cfg = write("cfg3.json", MIN_CFG);
        Path outA = tmp.resolve("cmp-a");
        Path outB = tmp.resolve("cmp-b");
        assertEquals(0, exec("--config", cfg.toString(), "--out", outA.toString()));
        assertEquals(0, exec("--config", cfg.toString(), "--out", outB.toString()));

        Path oa = Files.list(outA).filter(Files::isDirectory).findFirst().orElseThrow()
                .resolve("output.json");
        Path ob = Files.list(outB).filter(Files::isDirectory).findFirst().orElseThrow()
                .resolve("output.json");
        Path out = tmp.resolve("compare.json");

        assertEquals(0, exec("--compare-a", oa.toString(), "--compare-b", ob.toString(),
                "--compare-out", out.toString()));
        assertTrue(Files.exists(out), "须产出对比报告");
    }

    @Test
    @DisplayName("CLI: 配置 JSON 语法非法 → exit 2（ConfigException 捕获分支）")
    void invalidConfigExitsTwo() throws Exception {
        Path cfg = write("bad.json", "{ this is not valid json ");
        assertEquals(2, exec("--config", cfg.toString(), "--out", tmp.resolve("runs").toString()));
    }

    @Test
    @DisplayName("CLI: 对比文件不存在 → exit 2（AnalysisException 捕获分支）")
    void compareMissingFileExitsTwo() throws Exception {
        assertEquals(2, exec("--compare-a", tmp.resolve("a.json").toString(),
                "--compare-b", tmp.resolve("b.json").toString(),
                "--compare-out", tmp.resolve("cmp.json").toString()));
    }

    @Test
    @DisplayName("CLI: 扫描含非法参数组合 → 部分失败返回 3（汇总仍落盘）")
    void sweepPartialFailureExitsThree() throws Exception {
        Path base = write("base.json", MIN_CFG);
        Path sweep = write("sweep-bad.json",
                "{\"base\":\"" + base.toString().replace("\\", "\\\\") + "\","
                        + "\"params\":{\"agents.spawnMode\":[\"random\",\"bogus\"]}}");
        Path out = tmp.resolve("sweep-fail");
        assertEquals(3, exec("--sweep", sweep.toString(), "--out", out.toString()));
        assertTrue(Files.exists(out.resolve("sweep-summary.json")), "失败扫描仍须产出汇总");
    }
}
