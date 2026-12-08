package com.masonfire.env;

import com.masonfire.config.ScenarioConfig;
import com.masonfire.grid.Grid2D;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 阶段 4：可通行 cell 集合 diff 门禁（CI 可执行）。
 *
 * <p>两条防线：
 * <ol>
 *   <li><b>硬门禁</b>：同源网格派生的两个后端（程序化 / IFC 降级）必须逐 cell 完全一致，
 *       任何不一致立即 fail——这能抓住"改了墙合并规则却忘了同步另一处"的漂移；</li>
 *   <li><b>可选门禁</b>：跨分辨率（0.25 体素 ↔ 0.5 仿真 cell）输出差异报告，
 *       默认只报告；{@code -Denv.parity.strict=true} 时按
 *       {@code -Denv.parity.maxMismatch=<0..1>}（默认 0）判定失败。</li>
 * </ol>
 * 报告写到 {@code target/environment-parity-report.txt}，CI 可直接当产物收集。
 */
class EnvironmentParityTest {

    private static final int NX = 24;
    private static final int NY = 14;

    @TempDir Path dir;
    private EnvironmentInput input;

    @BeforeEach
    void setUp() throws Exception {
        Files.write(dir.resolve("semantic_info.json"),
                ("{\"floors\":1,\"floor_slabs\":[2],\"voxel_size\":0.25,"
                        + "\"origin_offset\":[-3.0,-2.0,-0.7],"
                        + "\"grid_dims\":[" + NX + "," + NY + ",8]}")
                        .getBytes(StandardCharsets.UTF_8));
        Files.write(dir.resolve("building.glb"), new byte[]{1});

        // 体素分辨率与仿真网格不同：宽高各是 2 倍，正好对应 0.25 vs 0.5。
        int bw = NX * 2, bh = NY * 2, d = 8;
        byte[] cells = new byte[bw * bh * d];
        int ground = 4;
        for (int x = 0; x < bw; x++) {
            for (int y = 0; y < bh; y++) {
                boolean border = x < 2 || y < 2 || x >= bw - 2 || y >= bh - 2;
                cells[(ground * bh + y) * bw + x] = (byte) (border
                        ? VoxelVolume.TYPE_WALL : VoxelVolume.TYPE_EMPTY);
            }
        }
        VoxelVolume.write(dir.resolve("voxel_grid.voxel"), bw, bh, d, 0.25, cells);

        ScenarioConfig cfg = new ScenarioConfig();
        cfg.building = new ScenarioConfig.Building();
        cfg.grid = new ScenarioConfig.Grid();
        cfg.grid.nx = NX;
        cfg.grid.ny = NY;
        cfg.grid.cellSizeM = 0.5;
        cfg.normalize();
        Grid2D grid = Grid2D.rectangle(NX, NY);
        grid.markExitCells("E1", Arrays.asList(new int[]{0, 1}));
        input = new EnvironmentInput(cfg, grid, null, dir);
    }

    @Test
    @DisplayName("硬门禁：同源网格的两个环境构件可通行集合必须逐 cell 一致")
    void sameGridBackendsMustNotDrift() throws Exception {
        PassabilityDiff.Report r = PassabilityDiff.compareProviders(input,
                ProceduralEnvironmentProvider.ID, IfcSubsetEnvironmentProvider.ID);
        assertTrue(r.both > 0, "样本网格必须存在可通行 cell");
        assertEquals(0.0, r.mismatchRate, 1e-12,
                "同源网格派生的环境后端发生漂移：\n" + r.text());
        assertEquals(1.0, r.jaccard, 1e-12);

        // 契约也必须一致：可通行指纹与几何实体数量漂移同样是"两套视图"事故。
        EnvironmentSpec a = EnvironmentRegistry.describe(
                ProceduralEnvironmentProvider.ID, input);
        EnvironmentSpec b = EnvironmentRegistry.describe(
                IfcSubsetEnvironmentProvider.ID, input);
        assertEquals(a.passabilityHash, b.passabilityHash);
        assertEquals(a.solidCount, b.solidCount);
        assertEquals(a.obstacleCount, b.obstacleCount);
    }

    @Test
    @DisplayName("可选门禁：跨分辨率差异输出 CI 报告，strict 模式下按阈值判定")
    void crossResolutionDiffIsReported() throws Exception {
        PassabilityDiff.Report r = PassabilityDiff.compareProviders(input,
                VoxelEnvironmentProvider.ID, ProceduralEnvironmentProvider.ID);
        assertTrue(r.union > 0);
        assertTrue(r.text().contains("mismatch"));

        Path report = Paths.get("target", "environment-parity-report.txt");
        Files.createDirectories(report.getParent());
        Files.write(report, r.text().getBytes(StandardCharsets.UTF_8));

        boolean strict = Boolean.parseBoolean(System.getProperty("env.parity.strict", "false"));
        double max = Double.parseDouble(System.getProperty("env.parity.maxMismatch",
                strict ? "0.0" : "1.0"));
        assertTrue(r.mismatchRate <= max,
                "跨分辨率环境漂移超过阈值 " + max + "：\n" + r.text());
    }

    @Test
    @DisplayName("diff 数学口径：对称差 / 并集，空集合不误报")
    void diffMathIsExact() {
        PassabilityDiff.Report r = PassabilityDiff.compare("A",
                new int[]{1, 2}, "B", new int[]{2, 3}, 4, 4);
        assertEquals(1, r.onlyA);
        assertEquals(1, r.onlyB);
        assertEquals(1, r.both);
        assertEquals(3, r.union);
        assertEquals(2.0 / 3.0, r.mismatchRate, 1e-12);
        assertEquals(1.0 / 3.0, r.jaccard, 1e-12);
        assertEquals(1, r.sampleOnlyA[0]);
        assertEquals(3, r.sampleOnlyB[0]);

        PassabilityDiff.Report same = PassabilityDiff.compare("A",
                new int[]{0, 5}, "A", new int[]{0, 5}, 4, 4);
        assertEquals(0.0, same.mismatchRate, 1e-12);
    }
}
