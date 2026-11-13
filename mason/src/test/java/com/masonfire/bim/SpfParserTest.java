package com.masonfire.bim;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * 阶段 B / B1：STEP SPF 子集解析器骨架。
 *
 * <p>夹具取自真实样例 {@code 一号办公楼1.ifc} 的实体行形态（IFC2X3 / EDM 导出器）：
 * {@code =} 后有空格、跨行、{@code \X2\} 中文转义、{@code .ELEMENT.} 枚举、
 * {@code ((0.,0.,3900.))} 嵌套列表、{@code IFCLABEL('x')} 带类型参数。
 */
public class SpfParserTest {

    private static final String HEADER =
            "ISO-10303-21;\n"
                    + "HEADER;\n"
                    + "FILE_DESCRIPTION(('ViewDefinition [CoordinationView_V2.0]'),'2;1');\n"
                    + "FILE_NAME('sample.ifc','2026-08-05T13:19:58',(''),(''),'EDM','exporter','');\n"
                    + "FILE_SCHEMA(('IFC2X3'));\n"
                    + "ENDSEC;\n"
                    + "DATA;\n";

    private static String spf(String body) {
        return HEADER + body + "\nENDSEC;\nEND-ISO-10303-21;\n";
    }

    // ------------------------------------------------------------ 正常解析

    @Test
    void parsesRealStyleEntitiesAndParameterTree() throws Exception {
        String body =
                "#105= IFCPROJECT('08zDwpTxTAPhKr0zyW3vZx',#41,'Project',$,$,(#97,#98),#92);\n"
                        + "#124= IFCBUILDINGSTOREY('guid',#41,'1F',$,'1F',#122,$,'1F',.ELEMENT.,0.);\n"
                        + "#126= IFCCARTESIANPOINT((0.,0.,3900.));\n"
                        + "#9= IFCTEST($,*,-1.5E-3,0.,42,.T.,\"0F\");";
        SpfModel model = new SpfParser().parse(spf(body));

        assertEquals("IFC2X3", model.schema());
        assertEquals(4, model.totalEntityCount());
        assertEquals(4, model.retainedEntityCount());
        assertTrue(model.warnings().isEmpty());

        SpfEntity project = model.entity(105L);
        assertNotNull(project);
        assertEquals("IFCPROJECT", project.type());
        assertEquals(7, project.paramCount());
        assertEquals("08zDwpTxTAPhKr0zyW3vZx", project.param(0).asString());
        assertSame(SpfValue.Kind.STRING, project.param(0).kind());
        assertTrue(project.param(1).isReference());
        assertEquals(41L, project.param(1).reference());
        assertTrue(project.param(3).isNull());
        assertSame(SpfValue.Kind.NULL, project.param(3).kind());
        assertTrue(project.param(5).isList());
        assertEquals(2, project.param(5).size());
        assertEquals(97L, project.param(5).item(0).reference());
        assertEquals(98L, project.param(5).item(1).reference());

        SpfEntity storey = model.entity(124L);
        assertSame(SpfValue.Kind.ENUM, storey.param(8).kind());
        assertEquals("ELEMENT", storey.param(8).asString());
        assertEquals(0.0, storey.param(9).asDouble(), 1e-12);
        assertSame(SpfValue.Kind.REAL, storey.param(9).kind());
        assertTrue(storey.param(99).isNull(), "越界参数应安全返回 $");

        SpfEntity point = model.entity(126L);
        SpfValue coords = point.param(0);
        assertSame(SpfValue.Kind.LIST, coords.kind());
        assertEquals(3, coords.size());
        assertArrayEquals(new double[]{0.0, 0.0, 3900.0}, new double[]{
                coords.item(0).asDouble(), coords.item(1).asDouble(), coords.item(2).asDouble()}, 1e-9);

        SpfEntity mixed = model.entity(9L);
        assertSame(SpfValue.Kind.NULL, mixed.param(0).kind());
        assertSame(SpfValue.Kind.OMITTED, mixed.param(1).kind());
        assertEquals(-1.5e-3, mixed.param(2).asDouble(), 1e-15);
        assertSame(SpfValue.Kind.REAL, mixed.param(3).kind());
        assertEquals(42L, mixed.param(4).asLong());
        assertSame(SpfValue.Kind.INTEGER, mixed.param(4).kind());
        assertEquals("T", mixed.param(5).asString());
        assertEquals("0F", mixed.param(6).asString());
        assertSame(SpfValue.Kind.BINARY, mixed.param(6).kind());
        assertTrue(Double.isNaN(mixed.param(0).asDouble()));
        assertEquals(0L, mixed.param(2).asLong());
    }

    @Test
    void decodesStepStringEscapes() throws Exception {
        String body = "#1= IFCTEST('It''s',"
                + "'\\X2\\987976EE7F1653F7\\X0\\',"           // 项目编号
                + "'\\X2\\68079AD8\\X0\\:\\X2\\6B638D1F\\X0\\'," // 标高:正负
                + "'a\\\\b','\\X\\41','\\S\\A','\\N\\','\\X4\\0001F600\\X0\\');";
        SpfModel model = new SpfParser().parse(spf(body));
        SpfEntity e = model.entity(1L);

        assertEquals("It's", e.param(0).asString());
        assertEquals("项目编号", e.param(1).asString());
        assertEquals("标高:正负", e.param(2).asString());
        assertEquals("a\\b", e.param(3).asString());
        assertEquals("A", e.param(4).asString());
        assertEquals("\u00C1", e.param(5).asString());
        assertEquals("\n", e.param(6).asString());
        assertEquals("\uD83D\uDE00", e.param(7).asString());
        assertTrue(model.warnings().isEmpty());
    }

    @Test
    void handlesMultilineEntitiesCommentsAndTypedParameters() throws Exception {
        String body =
                "/* 注释里有 ; 和 ' 和 DATA; 和 ENDSEC; 都不应干扰 */\n"
                        + "#300= IFCWALL('guid',#41,'wall \\X2\\5899\\X0\\',$,$,\n"
                        + "   #122,#310,$,.STANDARD.);\n"
                        + "#301= IFCPROPERTYSINGLEVALUE('h',$,IFCLABEL('3.0'),$);\n"
                        + "#302= IFCPOLYLINE((#1,\n#2,\n#3));";
        SpfModel model = new SpfParser().parse(spf(body));

        SpfEntity wall = model.entity(300L);
        assertEquals(9, wall.paramCount());
        assertEquals("wall 墙", wall.param(2).asString());
        assertEquals(41L, wall.param(1).reference());
        assertEquals("STANDARD", wall.param(8).asString());

        SpfValue typed = model.entity(301L).param(2);
        assertSame(SpfValue.Kind.TYPED, typed.kind());
        assertEquals("IFCLABEL", typed.asString());
        assertEquals(1, typed.size());
        assertEquals("3.0", typed.item(0).asString());

        assertEquals(3, model.entity(302L).param(0).size());
        assertEquals(3, model.countOf("IFCWALL") + model.countOf("IFCPROPERTYSINGLEVALUE")
                + model.countOf("IFCPOLYLINE"));
    }

    @Test
    void whitelistRetainsOnlySelectedEntitiesButCountsAll() throws Exception {
        String body = "#1= IFCWALL('a');\n#2= IFCDOOR('b');\n#3= IFCDOOR('c');\n#4= IFCWALL('d');";
        Set<String> wl = SpfParser.whitelist("ifcwall", "IFCDOOR");
        SpfModel all = new SpfParser().parse(spf(body));
        SpfModel onlyDoors = new SpfParser(SpfParser.whitelist("IFCDOOR")).parse(spf(body));
        SpfModel both = new SpfParser(wl).parse(spf(body));

        assertEquals(4, all.totalEntityCount());
        assertEquals(4, onlyDoors.totalEntityCount());
        assertEquals(2, onlyDoors.countOf("IFCDOOR"));
        assertEquals(2, onlyDoors.countOf("ifcwall"));
        assertEquals(0, onlyDoors.countOf("IFCUNKNOWN"));
        assertEquals(2, onlyDoors.retainedEntityCount());
        assertEquals(4, both.retainedEntityCount());
        assertNotNull(onlyDoors.entity(2L));
        assertNull(onlyDoors.entity(1L));
        assertEquals(2L, onlyDoors.typeCounts().get("IFCDOOR").longValue());
    }

    @Test
    void acceptsBomAndReaderAndPathInputs(@TempDir Path tmp) throws Exception {
        String content = spf("#7= IFCPROJECT('g');");
        assertEquals(1, new SpfParser().parse("\uFEFF" + content).totalEntityCount());
        assertEquals(1, new SpfParser().parse(new StringReader(content)).totalEntityCount());

        Path file = tmp.resolve("tiny.ifc");
        Files.write(file, content.getBytes(StandardCharsets.UTF_8));
        assertEquals(1, new SpfParser().parse(file).totalEntityCount());

        // 非 UTF-8 老式导出器：逐字节回退，不丢数据、不抛异常
        Path latin = tmp.resolve("latin.ifc");
        byte[] raw = spf("#8= IFCPROJECT('caf\u00E9');").getBytes(StandardCharsets.ISO_8859_1);
        Files.write(latin, raw);
        assertEquals("caf\u00E9", new SpfParser().parse(latin).entity(8L).param(0).asString());
    }

    @Test
    void toStringProducesSpfLikeRepresentation() throws Exception {
        SpfModel m = new SpfParser().parse(spf("#1= IFCA(1,$,#2,'x',.T.,(1,2),IFCLABEL('y'));"));
        String s = m.entity(1L).toString();
        assertEquals("#1=IFCA(1,$,#2,'x',.T.,(1,2),IFCLABEL('y'));", s);
        assertEquals("(1,2)", m.entity(1L).param(5).toString());
        assertEquals("#2", m.entity(1L).param(2).toString());
        assertEquals("*", SpfValue.ofOmitted().toString());
    }

    // ------------------------------------------------------------ BIM-001

    @Test
    void emptyOrStructurallyBrokenInputThrowsBim001() {
        String[] bad = {
                "",
                "   \n\t ",
                "not a step file",
                "ISO-10303-21;\nHEADER;\nFILE_SCHEMA(('IFC2X3'));\nENDSEC;\n", // 缺 DATA;
                "ISO-10303-21;\nDATA;\n#1=IFCA(1);\n",                            // 缺 ENDSEC;
                "ISO-10303-21;\nDATA;\nENDSEC;\n",                                // 空 DATA;
        };
        for (String s : bad) {
            BimException ex = assertThrows(BimException.class, () -> new SpfParser().parse(s), s);
            assertEquals("BIM-001", ex.code());
            assertTrue(ex.render().startsWith("[BIM-001] "));
        }
    }

    @Test
    void malformedEntityLinesThrowBim001() {
        String[] bad = {
                "#1=IFCA(1;",                 // 列表不闭合
                "#1=IFCA('oops);",           // 字符串不闭合
                "#1=IFCA(.BAD);",            // 枚举不闭合
                "#1=IFCA(1,,2);",            // 空参数
                "#1=IFCA(1)",                // 缺分号
                "1=IFCA(1);",                // 缺 #
                "=IFCA(1);",                 // 缺 id
                "#=IFCA(1);",                // 空 id
                "#1= (1);",                  // 缺类型
                "#1=IFCA 1;",                // 缺括号
                "#1=IFCA(1); GARBAGE;",      // 尾随垃圾
                "#1=IFCA(1E);",              // 非法数字
                "#1=IFCA(\u0001);",          // 非法字符
        };
        for (String body : bad) {
            BimException ex = assertThrows(BimException.class,
                    () -> new SpfParser().parse(spf(body)), body);
            assertEquals("BIM-001", ex.code(), body);
        }
    }

    @Test
    void nestingDepthGuardThrowsBim001() {
        StringBuilder sb = new StringBuilder("#1=IFCA(");
        for (int i = 0; i < 70; i++) {
            sb.append('(');
        }
        sb.append('1');
        for (int i = 0; i < 70; i++) {
            sb.append(')');
        }
        sb.append(");");
        BimException ex = assertThrows(BimException.class, () -> new SpfParser().parse(spf(sb.toString())));
        assertEquals("BIM-001", ex.code());
        assertTrue(ex.getMessage().contains("nesting"));
    }

    @Test
    void missingOrEmptyFileThrowsBim001(@TempDir Path tmp) throws Exception {
        BimException missing = assertThrows(BimException.class,
                () -> new SpfParser().parse(tmp.resolve("nope.ifc")));
        assertEquals("BIM-001", missing.code());

        Path empty = tmp.resolve("empty.ifc");
        Files.write(empty, new byte[0]);
        assertEquals("BIM-001", assertThrows(BimException.class,
                () -> new SpfParser().parse(empty)).code());

        assertEquals("BIM-001", assertThrows(BimException.class,
                () -> new SpfParser().parse((java.io.Reader) null)).code());
    }

    // ------------------------------------------------------------ 真实样例

    @Test
    void parsesRealIfcSampleWithWhitelist() throws Exception {
        Path sample = Paths.get("一号办公楼1.ifc");
        if (!Files.isRegularFile(sample)) {
            sample = Paths.get("..", "一号办公楼1.ifc");
        }
        assumeTrue(Files.isRegularFile(sample), "真实 IFC 样例不在工作区，跳过端到端解析");

        Set<String> wl = SpfParser.whitelist(
                "IFCPROJECT", "IFCBUILDINGSTOREY", "IFCWALL", "IFCWALLSTANDARDCASE",
                "IFCDOOR", "IFCEXTRUDEDAREASOLID", "IFCCARTESIANPOINT",
                "IFCSIUNIT", "IFCUNITASSIGNMENT");
        long start = System.currentTimeMillis();
        SpfModel model = new SpfParser(wl).parse(sample);
        long elapsed = System.currentTimeMillis() - start;

        assertEquals("IFC2X3", model.schema());
        assertEquals(107266L, model.totalEntityCount());
        assertEquals(28846L, model.countOf("IFCCARTESIANPOINT"));
        assertEquals(910L, model.countOf("IFCEXTRUDEDAREASOLID"));
        assertEquals(5L, model.countOf("IFCBUILDINGSTOREY"));
        assertEquals(115L, model.countOf("IFCWALL") + model.countOf("IFCWALLSTANDARDCASE"));
        assertEquals(103L, model.countOf("IFCDOOR"));
        assertEquals(30000, model.retainedEntityCount(), "白名单实体应恰好全部保留");
        assertFalse(model.entity(105L) == null, "IFCPROJECT(#105) 应可解析");
        assertEquals("项目编号", model.entity(105L).param(2).asString());
        assertTrue(elapsed < 30000L, "6.4MB 样例解析不应超过 30s，实测 " + elapsed + "ms");
    }
}
