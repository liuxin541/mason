package com.masonfire.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * FR-27 观测层：把页面里的剂量 / 影子基线纯计算块拿到 node 里跑断言。
 *
 * <p>剂量与影子基线在论文里是要写进图表的数，但它的实现原本长在 {@code fireescape.html} 里，
 * 直接读 DOM 与全局 {@code currentData}，Java 侧无从校验。这里把计算抽成页面内的
 * {@code MASON_DOSE_BEGIN/END} 标记块（{@code MasonDose}，不碰 DOM、不读页面状态），
 * 测试从 classpath 取页面、按标记截取整段、拼上断言脚本用 node 求值，再读回 JSON 逐个比对。
 *
 * <p><b>代价</b>：项目 47 个依赖 jar 里没有任何 JS 引擎，JDK 25 也不再带 Nashorn，所以只能借外部
 * {@code node}。本机无 node 时这些用例 {@code assumeTrue} 跳过——CI 上这四条不算硬门禁，
 * 但 {@link #doseBlockIsPureAndReused()} 不需要 node，始终守住院子里那份实现没被改回内联。
 */
class DoseMathTest {

    private static final ObjectMapper M = new ObjectMapper();

    private static final String RES = "/com/masonfire/server/fireescape.html";
    // V3-4：正式页切到 Vue 3 + Vite 单文件产物（esbuild 压缩）。起止定位改为：
    //   BEGIN = 带 @license 的注释（esbuild legalComments:'inline' 保留）；
    //   END   = MasonDose.ts 在块后紧接的副作用语句 `globalThis.__masonDoseEnd = true`（rollup 摇树后仍保留，
    //           挂在被摇掉的 export 上的注释会被删，所以不再用注释当 END 标记）。
    private static final String MARK_BEGIN = "/*! MASON_DOSE_BEGIN";
    private static final String MARK_BEGIN_KEY = "MASON_DOSE_BEGIN";
    private static final String MARK_END = "globalThis.__masonDoseEnd";

    @Test
    @DisplayName("AC-27-01: 剂量按 smoke[z][x][y] 与 persons[x,y,z] 对齐，火源格取全场最大")
    void smokeIndexAlignedWithSmokeZXY(@TempDir Path tmp) throws Exception {
        JsonNode r = run(tmp);

        assertEquals(42, r.path("pickXY").asInt(),
                "smoke 布局是 [z][x][y]；写错成 [y][x] 会取到同格另一维的值 7");
        assertEquals(42, r.path("pickFloor0").asInt());
        assertEquals(99, r.path("pickFloor1").asInt(), "z 必须参与索引，否则多层楼取到同一格");
        assertEquals(42, r.path("pickStride").asInt(), "stride 缩放：坐标 12,8 在 stride=4 下落到 3,2");
        assertEquals(33, r.path("pickClamp").asInt(), "越界坐标夹到边界格 (7,7)，不能抛异常");
        assertEquals(0, r.path("pickEmpty").asInt(), "没有烟场时按 0 计，不能中断采样");

        assertEquals(716, r.path("sourceCell").asInt(), "火源格浓度要取得到");
        assertEquals(716, r.path("globalMax").asInt(), "火源格应等于全场最大浓度");
    }

    @Test
    @DisplayName("AC-27-02: 剂量单调不减，仅在场者（含失能与救援队）计入")
    void doseAccumulatesMonotonicallyAndCountsOnlyOnField(@TempDir Path tmp) throws Exception {
        JsonNode r = run(tmp);

        assertTrue(r.path("mono").asBoolean(), "累计剂量不得因任何一步回落：" + r.path("doses"));
        assertEquals("[0,10,35]", r.path("doses").toString(), "每步浓度 0/10/25 累加成 0/10/35");
        assertEquals("[0,10,25]", r.path("rates").toString(), "本步增量是当步在场者浓度之和");
        assertEquals("[1,1,1]", r.path("heads").toString(), "在场人数逐步记录");

        // 失能者停在原地、救援队与其同格：三人各计一次，说明前端不看身份、也不按位置去重
        assertEquals(24, r.path("headOverlap").path("sum").asInt(), "3 人同格 3×8，不做身份或位置过滤");
        assertEquals(3, r.path("headOverlap").path("head").asInt());

        assertEquals(8, r.path("headSkipNull").path("sum").asInt(), "数组空洞要跳过，不能算成 NaN");
        assertEquals(1, r.path("headSkipNull").path("head").asInt());
        assertEquals(0, r.path("headEmpty").path("head").asInt(), "全员撤离后人数归零，剂量停在末值");
    }

    @Test
    @DisplayName("AC-27-04: 影子基线用跨度 ≥8 步差分，slope ≤ 0 归零")
    void slopeBeforeMatchesChangePointWindow(@TempDir Path tmp) throws Exception {
        JsonNode r = run(tmp);

        assertEquals(10.0, r.path("slopeSpan").asDouble(), 1e-9, "10 步差分 100/10，得到变更前斜率");
        assertEquals(0.0, r.path("slopeIdx0").asDouble(), "只有一个点算不出斜率，返回 0 而非 NaN");
        assertEquals(10.0, r.path("slopeShort").asDouble(), 1e-9,
                "够不着 8 步时退到最早采样点（这里 3 步差分），不能直接归零把影子基线抹平");
        assertEquals(0.0, r.path("slopeNegative").asDouble(), "slope<=0 归零，影子基线不下穿");
        assertEquals(0.0, r.path("slopeSameStep").asDouble(), "step 相同无跨度，返回 0");
        assertEquals(0.0, r.path("slopeOutOfRange").asDouble(), "下标越界返回 0");

        assertEquals(300.0, r.path("shadow").asDouble(), 1e-9, "分叉点 100@10 按斜率 10 外推到第 30 步");
        assertTrue(r.path("shadowNull").isNull(), "没有分叉点就没有影子基线");
        assertEquals(25.0, r.path("pct").asDouble(), 1e-9, "(500-400)/400");
        assertEquals(0.0, r.path("pctZero").asDouble(), "基准为 0 时不出百分比");
        assertEquals(2000, r.path("max").asInt(), "环形缓冲上限与页面常量一致");
    }

    @Test
    @DisplayName("AC-27-01/04: MasonDose 块不碰 DOM，页面其余位置复用同一份实现")
    void doseBlockIsPureAndReused() throws IOException {
        String page = pageSource();
        assertEquals(1, count(page, MARK_BEGIN_KEY), "标记块必须唯一，否则截取到的不是页面在跑的那份");

        String block = doseBlock(page);
        for (String banned : new String[]{"document", "window", "getElementById", "doseSamples",
                "currentData", "addLog", "doseFork"}) {
            assertFalse(block.contains(banned), "块内不得引用页面符号（否则 node 里求值即失败）：" + banned);
        }

        // Vue 3 + Vite 产物经 esbuild 压缩：模块内局部名（含 MasonDose 本身）会改短，属性名保持不变，
        // 且块内把同一份实现挂到 globalThis.MasonDose（压缩不改属性名）。所以下面按「压缩后仍稳定」的形态断言：
        // 1) 全局出口存在；2) 调用点仍在用 MasonDose 的 4 个方法（不依赖局部名与空格）。
        assertTrue(page.contains("globalThis.MasonDose="),
                "MasonDose 必须同时挂到 globalThis，产物里才能被 DoseMathTest 截块后的 node 脚本取到");
        assertTrue(java.util.regex.Pattern.compile(
                        "\\.slopeBefore\\([A-Za-z_$][\\w$]*,[A-Za-z_$][\\w$]*,8\\)").matcher(page).find(),
                "斜率必须委托块内实现（slopeBefore 第三参 8 = 最少 8 步窗口），否则测的不是页面实际在跑的代码");
        assertTrue(page.contains(".stepSum("), "doseSample 必须走 stepSum");
        assertTrue(page.contains(".shadowAt("),
                "曲线与读数必须共用 shadowAt，避免两处外推口径漂移");
        assertTrue(page.contains(".shadowPct("), "百分比口径同样只留一份");
    }

    // ===== 载体：截块 + 交给 node =====

    /** 断言脚本：只依赖块内导出的 MasonDose，跑完把结果打成一行 JSON。 */
    private static final String PROBE = """
            function emptyGrid(nz, nx, ny) {
                var g = [];
                for (var z = 0; z < nz; z++) {
                    var lx = [];
                    for (var x = 0; x < nx; x++) {
                        var ly = [];
                        for (var y = 0; y < ny; y++) ly.push(0);
                        lx.push(ly);
                    }
                    g.push(lx);
                }
                return g;
            }
            var out = {};

            // A. 索引对齐
            var g1 = emptyGrid(1, 8, 8);
            g1[0][3][2] = 42;
            g1[0][2][3] = 7;
            g1[0][7][7] = 33;   // 边界格，给越界夹取一个可区分的值
            out.pickXY = MasonDose.smokeAt({ smoke: g1 }, [3, 2, 0]);
            var g2 = emptyGrid(2, 8, 8);
            g2[0][3][2] = 42;
            g2[1][3][2] = 99;
            out.pickFloor0 = MasonDose.smokeAt({ smoke: g2 }, [3, 2, 0]);
            out.pickFloor1 = MasonDose.smokeAt({ smoke: g2 }, [3, 2, 1]);
            out.pickStride = MasonDose.smokeAt({ smoke: g1, stride: 4 }, [12, 8, 0]);
            out.pickClamp = MasonDose.smokeAt({ smoke: g1 }, [999, 999, 9]);
            out.pickEmpty = MasonDose.smokeAt({}, [1, 1, 0]);
            var g3 = emptyGrid(1, 40, 30);
            g3[0][26][18] = 716;
            g3[0][20][18] = 210;
            out.sourceCell = MasonDose.smokeAt({ smoke: g3 }, [26, 18, 0]);
            out.globalMax = 0;
            for (var sx = 0; sx < 40; sx++) {
                for (var sy = 0; sy < 30; sy++) {
                    if (g3[0][sx][sy] > out.globalMax) out.globalMax = g3[0][sx][sy];
                }
            }

            // B. 单调 + 在场者计数
            var seq = [0, 10, 25];
            var acc = 0;
            var prev = -1;
            out.mono = true;
            out.doses = [];
            out.rates = [];
            out.heads = [];
            for (var i = 0; i < seq.length; i++) {
                var gg = emptyGrid(1, 4, 4);
                gg[0][0][0] = seq[i];
                var s = MasonDose.stepSum({ smoke: gg, persons: [[0, 0, 0]] });
                acc += s.sum;
                if (prev >= 0 && acc < prev) out.mono = false;
                prev = acc;
                out.doses.push(acc);
                out.rates.push(s.sum);
                out.heads.push(s.head);
            }
            var g4 = emptyGrid(1, 4, 4);
            g4[0][1][1] = 8;
            out.headOverlap = MasonDose.stepSum({ smoke: g4, persons: [[1, 1, 0], [1, 1, 0], [1, 1, 0]] });
            out.headSkipNull = MasonDose.stepSum({ smoke: g4, persons: [[1, 1, 0], null] });
            out.headEmpty = MasonDose.stepSum({ smoke: g4, persons: [] });

            // C. 影子基线
            var s2 = [{ step: 0, dose: 0 }, { step: 4, dose: 40 }, { step: 10, dose: 100 }];
            out.slopeSpan = MasonDose.slopeBefore(s2, 2, 8);
            out.slopeIdx0 = MasonDose.slopeBefore(s2, 0, 8);
            out.slopeShort = MasonDose.slopeBefore([{ step: 0, dose: 0 }, { step: 3, dose: 30 }], 1, 8);
            out.slopeNegative = MasonDose.slopeBefore([{ step: 0, dose: 100 }, { step: 10, dose: 50 }], 1, 8);
            out.slopeSameStep = MasonDose.slopeBefore([{ step: 0, dose: 5 }, { step: 0, dose: 9 }], 1, 8);
            out.slopeOutOfRange = MasonDose.slopeBefore(s2, 9, 8);
            out.shadow = MasonDose.shadowAt({ step: 10, dose: 100, slope: 10 }, 30);
            out.shadowNull = MasonDose.shadowAt(null, 30);
            out.pct = MasonDose.shadowPct(500, 400);
            out.pctZero = MasonDose.shadowPct(500, 0);
            out.max = MasonDose.MAX;

            console.log(JSON.stringify(out));
            """;

    private static JsonNode run(Path tmp) throws Exception {
        String node = findNode();
        Assumptions.assumeTrue(node != null,
                "本机没有 node，跳过前端剂量口径验证（CI 无 node 时这四条不计入门禁）");

        Path js = tmp.resolve("mason-dose-probe.js");
        Files.writeString(js, doseBlock(pageSource()) + System.lineSeparator() + PROBE,
                StandardCharsets.UTF_8);

        ProcessBuilder pb = new ProcessBuilder(node, js.toString());
        pb.redirectErrorStream(true);
        Process p = pb.start();
        String out;
        try (InputStream in = p.getInputStream()) {
            out = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        assertTrue(p.waitFor(120, TimeUnit.SECONDS), "node 未在 120s 内结束");
        assertEquals(0, p.exitValue(), "node 退出码非 0：\n" + out);

        String last = null;
        for (String line : out.split("\n")) {
            String t = line.trim();
            if (t.startsWith("{") && t.endsWith("}")) {
                last = t;
            }
        }
        assertNotNull(last, "node 没有输出 JSON：\n" + out);
        return M.readTree(last);
    }

    private static String pageSource() throws IOException {
        try (InputStream in = DoseMathTest.class.getResourceAsStream(RES)) {
            assertNotNull(in, "classpath 缺少 " + RES + "（资源由 mvn compile 复制，先跑一次编译）");
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /** 取标记之间的整段；页面改动导致标记缺失时在这里直接失败，而不是让 node 报语法错。 */
    private static String doseBlock(String page) {
        int b = page.indexOf(MARK_BEGIN);
        int e = page.indexOf(MARK_END, Math.max(b, 0));
        assertTrue(b >= 0 && e > b, "页面缺少剂量块起止标记（" + MARK_BEGIN + " … " + MARK_END + "）");
        return page.substring(b, e);
    }

    private static int count(String hay, String needle) {
        int n = 0;
        int i = hay.indexOf(needle);
        while (i >= 0) {
            n++;
            i = hay.indexOf(needle, i + needle.length());
        }
        return n;
    }

    /** 在 PATH 上找 node；找不到返回 null，由调用方 assume 跳过。 */
    private static String findNode() {
        String path = System.getenv("PATH");
        if (path == null) {
            return null;
        }
        boolean win = System.getProperty("os.name", "").toLowerCase().contains("win");
        for (String dir : path.split(File.pathSeparator)) {
            if (dir == null || dir.isEmpty()) {
                continue;
            }
            Path p = Path.of(dir, win ? "node.exe" : "node");
            if (Files.isRegularFile(p) && Files.isExecutable(p)) {
                return p.toString();
            }
        }
        return null;
    }
}
