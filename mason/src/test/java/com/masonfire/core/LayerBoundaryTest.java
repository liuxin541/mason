package com.masonfire.core;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * 分层边界守卫（V1.2 内核解耦的第一道护栏，对应 PRD-PROD §5.1 P1「内核零领域引用」）。
 *
 * <p>AC/TC 编号待 V1.2 定稿时分配（V1.2 目前只是 §5.1 的方向挂账，尚无冻结的 AC 条目，
 * 故不预先占用编号，避免出现"测试有编号、PRD 无对应 AC"的悬空引用）。
 *
 * <p>本用例直接读源码文本判断包间引用，不依赖编译产物或第三方架构测试库（离线依赖里没有
 * ArchUnit）。守卫的是单向依赖：**内核包不得 import 领域包与应用层**，反向（领域 → 内核）是
 * 允许的，因为领域构件本就建立在内核契约之上。
 *
 * <p>分层口径与 `docs/internal/platform-evolution-plan.md` §5 P0 一致：
 * <ul>
 *   <li>内核：{@code core / grid / output / analysis / reproduce / experiment / util / field}；
 *   <li>领域：{@code fire / agent / facility / bim / env}；
 *   <li>应用层：{@code server / cli}；
 *   <li>{@code config} 暂不定性，故不在两侧任何集合里（它同时被内核与领域引用）。
 * </ul>
 *
 * <p>V1.2 收口：内核包对领域包与 {@code app} 的引用已全部清零，{@link #KNOWN} 为空表。
 * 规则是**棘轮**：
 * <ul>
 *   <li>新增任何一处 → 失败（不许技术债回流）；</li>
 *   <li>不许再加例外条目——清单为空即目标达成，任何新违规都必须直接改代码消除；</li>
 *   <li>因此若将来确实需要临时例外，必须同时在本注释里写明处置动因与消除期限。</li>
 * </ul>
 */
public class LayerBoundaryTest {

    /** 内核包：可以依赖彼此，不得依赖领域与应用层。 */
    private static final Set<String> KERNEL = setOf(
            "core", "grid", "output", "analysis", "reproduce", "experiment", "util", "field");

    /** 禁区：领域包 + 应用层（内核一律不得 import）。 */
    private static final Set<String> FOREIGN = setOf(
            "fire", "agent", "facility", "bim", "env", "server", "cli");

    /**
     * 已知违规基线（V1.2 待消除）。键 = {@code 相对源码根的路径|被引用的包}，值 = 处置方式。
     * 消一处就删一条，不得只删不改，也不得只改不删。
     */
    private static final Map<String, String> KNOWN = new LinkedHashMap<String, String>();

    static {
        // A 类：位置错误——领域知识放进了内核包，搬迁即可，不需要抽象
        // （已消除：core/ComponentWiring.java|fire —— 已迁到 com.masonfire.fire.ComponentWiring）
        // C 类：只读视图——内核对领域数据的观察面，需抽只读访问器
        // （已消除：output/FrameRenderer.java|fire —— 改为吃 FieldInput 的逐 cell 标量场；
        //   已消除：analysis/MetricsCollector.java|agent —— 改为吃 analysis.MetricSnapshot，
        //   状态码到「失能/stuck」的翻译移到 AgentMetrics.toSnapshot()）
        // B 类：结构性耦合——内核上下文与调度器直接持有领域构件类型
        // （已消除：core/SimContext.java|facility —— agentView 改持 spi.AgentContext，
        //   出口计数下沉为 Grid2D.countActiveExits()；已消除：core/SimEngine.java|facility ——
        //   设施调度改经 spi.FacilitySystem / FacilitySystemFactory）
        // （已消除：core/SimContext.java|agent、core/SimEngine.java|agent —— 构造期注入与调度
        //   改经 spi.AgentModule / spi.AgentModuleConfig / spi.AgentOutput，指标改吃
        //   spi.AgentModule.metricSnapshot() 返回的 analysis.MetricSnapshot）
        // 当前基线：0 条。
    }

    @Test
    void kernelDoesNotImportDomainOrApp() throws IOException {
        Path root = Paths.get("src", "main", "java", "com", "masonfire");
        assertTrue(Files.isDirectory(root),
                "找不到生产源码目录 " + root.toAbsolutePath()
                        + "（本用例须在 mason 模块根执行，依赖 working directory）");

        Set<String> actual = new LinkedHashSet<String>();
        try (Stream<Path> files = Files.walk(root)) {
            List<Path> javas = files.filter(p -> p.toString().endsWith(".java")).collect(Collectors.toList());
            for (Path p : javas) {
                String text = new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
                String pkg = packageOf(text);
                if (pkg == null || !KERNEL.contains(pkg)) {
                    continue;
                }
                String rel = root.relativize(p).toString().replace('\\', '/');
                for (String target : foreignRefsOf(text)) {
                    if (FOREIGN.contains(target)) {
                        actual.add(rel + "|" + target);
                    }
                }
            }
        }

        List<String> added = new ArrayList<String>();
        for (String a : actual) {
            if (!KNOWN.containsKey(a)) {
                added.add(a);
            }
        }
        List<String> stale = new ArrayList<String>();
        for (String k : KNOWN.keySet()) {
            if (!actual.contains(k)) {
                stale.add(k);
            }
        }

        if (!added.isEmpty()) {
            fail("内核新增了对领域/应用层的依赖（" + added.size() + " 处）：\n  "
                    + String.join("\n  ", added)
                    + "\n内核包（" + KERNEL + "）不得 import " + FOREIGN
                    + "。请改为在内核侧定义接口、由领域实现，或把领域知识移出内核包。");
        }
        if (!stale.isEmpty()) {
            StringBuilder sb = new StringBuilder();
            for (String k : stale) {
                sb.append("\n  ").append(k).append("  ——").append(KNOWN.get(k));
            }
            fail("已知例外里有 " + stale.size() + " 条已经不再违规，请从 KNOWN 删除："
                    + sb + "\n（棘轮规则：消除必须与删条目同时完成，避免清单变成永久豁免）");
        }
    }

    /** 取文件所属的二级包名；非 {@code com.masonfire.X} 形式返回 null。 */
    private static String packageOf(String text) {
        Matcher m = Pattern.compile("(?m)^\\s*package\\s+com\\.masonfire\\.([a-z0-9]+)\\s*;").matcher(text);
        return m.find() ? m.group(1) : null;
    }

    /** 取文件全部 {@code import com.masonfire.X.*} 的二级包名（去重、排序）。 */
    private static Set<String> importsOf(String text) {
        Set<String> out = new LinkedHashSet<String>();
        Matcher m = Pattern.compile("(?m)^\\s*import\\s+(?:static\\s+)?com\\.masonfire\\.([a-z0-9]+)\\.").matcher(text);
        while (m.find()) {
            out.add(m.group(1));
        }
        return out;
    }

    /**
     * 取文件对内核包之外的全部二级包引用：import 与全限定名两种写法都算。
     *
     * <p>只扫 import 会漏报：例如 {@code SimContext} 里直接写了
     * {@code com.masonfire.facility.WindowPlugin.countActiveExits(...)} 且没有 import 行，
     * 旧版守卫看不见它。这里先把注释与字符串字面量剥掉，再扫代码文本里的
     * {@code com.masonfire.X.} 形式，保证「改用全限定名绕开守卫」这条路也被堵上。
     */
    private static Set<String> foreignRefsOf(String text) {
        Set<String> out = new LinkedHashSet<String>(importsOf(text));
        String code = stripCommentsAndStrings(text);
        Matcher m = Pattern.compile("com\\.masonfire\\.([a-z0-9]+)\\.").matcher(code);
        while (m.find()) {
            out.add(m.group(1));
        }
        return out;
    }

    /** 剥掉块注释、行注释、字符串与字符字面量，只留真正的代码文本。 */
    private static String stripCommentsAndStrings(String text) {
        String s = Pattern.compile("(?s)/\\*.*?\\*/").matcher(text).replaceAll(" ");
        s = Pattern.compile("(?m)//.*$").matcher(s).replaceAll(" ");
        s = Pattern.compile("\"(?:\\\\.|[^\"\\\\])*\"").matcher(s).replaceAll("\"\"");
        s = Pattern.compile("'(?:\\\\.|[^'\\\\])'").matcher(s).replaceAll("''");
        return s;
    }

    private static Set<String> setOf(String... items) {
        return new LinkedHashSet<String>(Arrays.asList(items));
    }
}