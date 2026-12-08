package com.masonfire.bim;

import com.masonfire.grid.Grid2D;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 阶段 B / B3：目标楼层 2D 提取（AC-01-01/05、3D 不写回仿真状态）。 */
class PlanExtractorTest {

    private static PlanExtractor.Options opts(int gx, int gy) {
        return new PlanExtractor.Options("1F", 0.5, gx, gy, 0.0, 0.0, 20);
    }

    @Test
    @DisplayName("AC-01-01 最小 IFC → 合法 2D 网格 + 出口候选 + 燃料覆盖")
    void minimalPlanIsUsable() throws Exception {
        BuildingGeometry g = GeometryImporter.importIfc(IfcFixtures.spf());
        PlanExtractor.Result r = PlanExtractor.extract(g, opts(120, 120));

        assertEquals("1F", r.storeyName);
        // bounds 10m x 8m + 2 cell 留白 → 24 x 20
        assertEquals(24, r.grid.nx());
        assertEquals(20, r.grid.ny());
        assertFalse(r.exitCells.isEmpty());
        assertTrue(r.exitCells.size() <= 20);
        assertTrue(r.fuelCellIndices.length > 0);
        assertNullInvalidExit(r.grid);
        assertTrue(r.warnings.isEmpty() || r.warnings.size() < 10);

        int walls = 0;
        int passable = 0;
        for (int i = 0; i < r.grid.size(); i++) {
            byte t = r.grid.cellTypeAt(i);
            if (t == Grid2D.IMPASSABLE) {
                walls++;
            } else if (r.grid.isStaticallyPassable(i)) {
                passable++;
            }
        }
        assertTrue(walls > 0, "墙段应栅格化为 IMPASSABLE");
        assertTrue(passable > 0, "应存在可通行区域");
        assertEquals(passable, r.fuelCellIndices.length);
    }

    @Test
    @DisplayName("B4 判据：剥离 3D 表后逐 cell 完全一致（3D 不写回仿真状态）")
    void threeDTableDoesNotAffectPlan() throws Exception {
        BuildingGeometry full = GeometryImporter.importIfc(IfcFixtures.spf());
        BuildingGeometry flat = full.without3D();
        PlanExtractor.Result a = PlanExtractor.extract(full, opts(120, 120));
        PlanExtractor.Result b = PlanExtractor.extract(flat, opts(120, 120));

        assertEquals(a.grid.nx(), b.grid.nx());
        assertEquals(a.grid.ny(), b.grid.ny());
        for (int i = 0; i < a.grid.size(); i++) {
            assertEquals(a.grid.cellTypeAt(i), b.grid.cellTypeAt(i), "cell " + i);
            assertEquals(a.grid.exitIndexAt(i), b.grid.exitIndexAt(i), "exitId at " + i);
        }
        assertEquals(a.exitCells.keySet(), b.exitCells.keySet());
        assertTrue(full.has3D());
        assertFalse(flat.has3D());
    }

    @Test
    @DisplayName("AC-01-05 推导网格超 building.gridMax → BIM-003")
    void oversizedGridThrowsBim003() throws Exception {
        BuildingGeometry g = GeometryImporter.importIfc(IfcFixtures.spf());
        BimException e = assertThrows(BimException.class,
                () -> PlanExtractor.extract(g, opts(10, 10)));
        assertEquals("BIM-003", e.code());
        assertTrue(e.getMessage().contains("exceeds building.gridMax"));
    }

    @Test
    @DisplayName("AC-01-05 几何面数超 gridMax 面积 → BIM-003")
    void tooManyFacesThrowsBim003() {
        // 1m x 1m 包围盒 → 6x6 网格（尺寸不超限），但 120 面墙 > 10x10 面积
        List<WallSegment> walls = new ArrayList<WallSegment>();
        for (int i = 0; i < 120; i++) {
            walls.add(new WallSegment(100 + i, "1F", 0, 0, 1, 0, 0.2, 3, 0));
        }
        UnitContext unit = new UnitContext(0.001, 11, "test");
        BuildingGeometry g = new BuildingGeometry("IFC2X3", "hash", unit,
                Collections.singletonList(new Storey(20, "1F", 0, 21, 0)),
                walls, Collections.<DoorOpening>emptyList(), Collections.<Slab>emptyList(),
                Collections.<Solid3D>emptyList(), Collections.<String>emptyList());
        BimException e = assertThrows(BimException.class,
                () -> PlanExtractor.extract(g, opts(10, 10)));
        assertEquals("BIM-003", e.code());
        assertTrue(e.getMessage().contains("face count"));
    }

    @Test
    @DisplayName("无可用几何 / cellSizeM 非法 → BIM-002 / CFG-008")
    void invalidInputsAreRejected() {
        UnitContext unit = new UnitContext(0.001, 11, "test");
        BuildingGeometry empty = new BuildingGeometry("IFC2X3", "hash", unit,
                Collections.singletonList(new Storey(20, "1F", 0, 21, 0)),
                Collections.<WallSegment>emptyList(), Collections.<DoorOpening>emptyList(),
                Collections.<Slab>emptyList(), Collections.<Solid3D>emptyList(),
                Collections.<String>emptyList());
        BimException a = assertThrows(BimException.class,
                () -> PlanExtractor.extract(empty, opts(120, 120)));
        assertEquals("BIM-002", a.code());

        BimException b = assertThrows(BimException.class,
                () -> PlanExtractor.extract(null, opts(120, 120)));
        assertEquals("BIM-002", b.code());

        PlanExtractor.Options bad = new PlanExtractor.Options("1F", 0.0, 120, 120, 0, 0, 20);
        BimException c = assertThrows(BimException.class,
                () -> PlanExtractor.extract(empty, bad));
        assertEquals("CFG-008", c.code());
    }

    private static void assertNullInvalidExit(Grid2D grid) {
        assertEquals(null, grid.firstInvalidExit());
    }
}
