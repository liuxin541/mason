package com.masonfire.bim;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** 阶段 B / B2：ifc-subset-v1 白名单语义映射（AC-01-01/02/03/04）。 */
class IfcSubsetImporterTest {

    @Test
    @DisplayName("AC-01-01 最小 IFC 映射为 BuildingGeometry：单位、楼层、墙段、门、楼板")
    void minimalIfcMapsToGeometry() throws Exception {
        BuildingGeometry g = GeometryImporter.importIfc(IfcFixtures.spf());

        assertEquals("IFC2X3", g.schema());
        assertEquals(0.001, g.unit().metersPerUnit(), 1e-15);
        assertEquals(11L, g.unit().sourceEntityId());
        assertEquals(1, g.storeys().size());
        assertEquals("1F", g.storeys().get(0).name);
        assertEquals(0.0, g.storeys().get(0).elevationM, 1e-12);

        assertEquals(1, g.walls().size());
        WallSegment w = g.walls().get(0);
        // 放置链：(1000,2000) mm + 90° 旋转；局部 (0,0)->(5000,0) mm
        assertEquals(1.0, w.x1, 1e-9);
        assertEquals(2.0, w.y1, 1e-9);
        assertEquals(1.0, w.x2, 1e-9);
        assertEquals(7.0, w.y2, 1e-9);
        assertEquals(0.25, w.thicknessM, 1e-9);
        assertEquals(3.0, w.heightM, 1e-9);
        assertEquals("1F", w.storey);

        assertEquals(1, g.doors().size());
        DoorOpening d = g.doors().get(0);
        assertEquals(6.0, d.x, 1e-9);
        assertEquals(2.0, d.y, 1e-9);
        // IFC2X3 IfcDoor: 参数 8 = OverallHeight，参数 9 = OverallWidth
        assertEquals(2.1, d.heightM, 1e-9);
        assertEquals(0.9, d.widthM, 1e-9);

        assertEquals(1, g.slabs().size());
        assertEquals(5, g.slabs().get(0).vertexCount());
        assertTrue(g.has3D());
        assertTrue(g.solids().size() >= 3);

        double[] bounds = g.boundsOf("1F");
        assertNotNull(bounds);
        assertEquals(0.0, bounds[0], 1e-9);
        assertEquals(10.0, bounds[2], 1e-9);
    }

    @Test
    @DisplayName("AC-01-03 单位上下文缺失 → BIM-002")
    void missingUnitThrowsBim002() {
        String bad = IfcFixtures.replace(
                "#1= IFCPROJECT('g',$,'proj',$,$,$,$,(#2),#10);",
                "#1= IFCPROJECT('g',$,'proj',$,$,$,$,(#2),$);",
                "#10= IFCUNITASSIGNMENT((#11));\n", "",
                "#11= IFCSIUNIT(*,.LENGTHUNIT.,.MILLI.,.METRE.);\n", "");
        BimException e = assertThrows(BimException.class,
                () -> GeometryImporter.importIfc(bad));
        assertEquals("BIM-002", e.code());
    }

    @Test
    @DisplayName("AC-01-03 未知单位名称 / 未知前缀 → BIM-002，不猜测换算")
    void unknownUnitThrowsBim002() {
        String badName = IfcFixtures.replace(".MILLI.,.METRE.", ".MILLI.,.INCH.");
        BimException a = assertThrows(BimException.class,
                () -> GeometryImporter.importIfc(badName));
        assertEquals("BIM-002", a.code());

        String badPrefix = IfcFixtures.replace(".MILLI.,.METRE.", ".EXA.,.METRE.");
        BimException b = assertThrows(BimException.class,
                () -> GeometryImporter.importIfc(badPrefix));
        assertEquals("BIM-002", b.code());
    }

    @Test
    @DisplayName("AC-01-02 损坏 SPF → BIM-001")
    void malformedSpfThrowsBim001() {
        BimException e = assertThrows(BimException.class,
                () -> GeometryImporter.importIfc("this is not a STEP file"));
        assertEquals("BIM-001", e.code());
        assertTrue(e.render().startsWith("[BIM-001]"));
    }

    @Test
    @DisplayName("AC-01-04 同一输入重复导入 inputHash 一致，不同输入不同")
    void inputHashIsStable(@TempDir Path tmp) throws Exception {
        String content = IfcFixtures.spf();
        BuildingGeometry a = GeometryImporter.importIfc(content);
        BuildingGeometry b = GeometryImporter.importIfc(content);
        assertEquals(a.inputHash(), b.inputHash());
        assertEquals(64, a.inputHash().length());

        Path p = IfcFixtures.write(tmp, content);
        BuildingGeometry fromFile = GeometryImporter.importIfc(p);
        assertEquals(a.inputHash(), fromFile.inputHash());

        BuildingGeometry changed = GeometryImporter.importIfc(content + "\n/* changed */\n");
        assertFalse(a.inputHash().equals(changed.inputHash()));
    }

    @Test
    @DisplayName("放置链父子递归：平移 + Z 轴旋转组合正确")
    void placementChainComposition() {
        Placement parent = Placement.fromAngle(10, 20, 1, Math.PI / 2);
        Placement child = Placement.fromAngle(3, 0, 2, 0);
        Placement world = parent.compose(child);
        // parent 旋转 90°：child 的 (3,0) 变成 (0,3)
        assertEquals(10.0, world.x, 1e-9);
        assertEquals(23.0, world.y, 1e-9);
        assertEquals(3.0, world.z, 1e-9);
        double[] p = world.apply(2, 0, 0);
        assertEquals(10.0, p[0], 1e-9);
        assertEquals(25.0, p[1], 1e-9);
    }

    @Test
    @DisplayName("目标楼层按名称 / 序号选择；剥离 3D 不改变 2D 几何")
    void storeyLookupAnd3dDegrade() throws Exception {
        BuildingGeometry g = GeometryImporter.importIfc(IfcFixtures.spf());
        assertEquals("1F", g.storey(null).name);
        assertEquals("1F", g.storey("1F").name);
        assertEquals("1F", g.storey("0").name);
        assertNull(g.storey("9F"));

        BuildingGeometry flat = g.without3D();
        assertFalse(flat.has3D());
        assertEquals(0, flat.solids().size());
        assertEquals(g.walls().size(), flat.walls().size());
        assertEquals(g.doors().size(), flat.doors().size());
        assertEquals(g.slabs().size(), flat.slabs().size());
        assertEquals(g.boundsOf("1F")[2], flat.boundsOf("1F")[2], 1e-12);
    }

    @Test
    @DisplayName("真实样例 一号办公楼1.ifc：5 楼层 / 门数对账 / 3D 几何表非空")
    void realSampleMapsWithExpectedCounts() throws Exception {
        Path real = IfcFixtures.realIfc();
        assumeTrue(real != null && Files.isRegularFile(real), "real IFC sample not present");
        BuildingGeometry g = GeometryImporter.importIfc(real);

        assertEquals("IFC2X3", g.schema());
        assertEquals(0.001, g.unit().metersPerUnit(), 1e-15);
        assertEquals(5, g.storeys().size());
        assertEquals("1F", g.storeys().get(0).name);
        assertEquals(3900.0 / 1000.0, g.storeys().get(1).elevationM, 1e-6);

        // 实测口径：115 面墙中 111 条 Axis 中心线可解析（4 条 Clipping-only 跳过并警告）；
        // 103 门全部解析；63 楼板中 51 个轮廓可识别。
        assertTrue(g.walls().size() >= 100, "walls=" + g.walls().size());
        assertEquals(103, g.doors().size());
        assertTrue(g.slabs().size() > 0);
        assertTrue(g.solids().size() > 100);
        assertTrue(g.warnings().size() <= 200);

        double[] bounds = g.boundsOf("1F");
        assertNotNull(bounds);
        assertTrue(bounds[2] - bounds[0] > 10.0, "1F width (m)");
        assertTrue(bounds[3] - bounds[1] > 5.0, "1F height (m)");

        for (WallSegment w : g.walls()) {
            assertNotNull(w.storey);
            assertTrue(w.thicknessM > 0);
            assertTrue(w.heightM > 0);
        }
    }
}
