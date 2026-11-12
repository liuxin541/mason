package com.masonfire.grid;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** §6.2.12 / §6.2.13，TC-UT-037~042。 */
class Grid2dTest {

    @Test
    @DisplayName("TC-UT-040 8 方向编码表（dx,dy，顺时针从北）")
    void directionTable() {
        int[][] expected = {{0, -1}, {1, -1}, {1, 0}, {1, 1}, {0, 1}, {-1, 1}, {-1, 0}, {-1, -1}};
        for (int d = 0; d < 8; d++) {
            assertEquals(expected[d][0], Direction.dx(d), "dx of " + d);
            assertEquals(expected[d][1], Direction.dy(d), "dy of " + d);
            assertEquals(d, Direction.of(d).code());
        }
        assertArrayEquals(new int[]{0, 2, 4, 6}, Direction.FOUR_NEIGHBORS);
    }

    @Test
    @DisplayName("TC-UT-041 反向/左转/右转用 &7 位运算，负数输入仍非负")
    void directionArithmetic() {
        assertEquals(4, Direction.opposite(0));
        assertEquals(6, Direction.left(0));
        assertEquals(2, Direction.right(0));
        assertEquals(2, Direction.opposite(6));
        for (int d = -16; d < 32; d++) {
            int a = Direction.opposite(d);
            int b = Direction.left(d);
            int c = Direction.right(d);
            assertTrue(a >= 0 && a <= 7);
            assertTrue(b >= 0 && b <= 7);
            assertTrue(c >= 0 && c <= 7);
            assertEquals(d & 7, Direction.opposite(a));
        }
    }

    @Test
    @DisplayName("TC-UT-042 七方向候选：左前>右前>左>右>左后>右后>后")
    void lateralCandidates() {
        assertArrayEquals(new int[]{7, 1, 6, 2, 5, 3, 4}, Direction.lateralCandidates(0));
        for (int facing = 0; facing < 8; facing++) {
            int[] c = Direction.lateralCandidates(facing);
            assertEquals(7, c.length);
            Set<Integer> seen = new HashSet<Integer>();
            for (int v : c) {
                assertTrue(v >= 0 && v <= 7);
                assertTrue(seen.add(v), "duplicated candidate");
            }
            assertFalse(seen.contains(facing), "facing itself is not a lateral candidate");
        }
    }

    @Test
    @DisplayName("TC-UT-037 isPassable 语义：floor/exit/door 可通行，impassable 不可")
    void isPassableSemantics() {
        Grid2D g = Grid2D.rectangle(6, 5);
        assertEquals(30, g.size());
        assertFalse(g.isPassable(0, 0));
        assertTrue(g.isPassable(1, 1));
        assertEquals(Grid2D.FLOOR, g.cellTypeAt(1, 1));
        g.setCellType(2, 2, Grid2D.DOOR);
        assertTrue(g.isPassable(2, 2));
        g.setCellType(2, 2, Grid2D.IMPASSABLE);
        assertFalse(g.isPassable(2, 2));
        assertFalse(g.isPassable(-1, 1));
        assertFalse(g.isPassable(6, 1));
    }

    @Test
    @DisplayName("TC-UT-038 fireBlocked 是独立数组，不改 cellType，可恢复")
    void fireBlockedDoesNotChangeCellType() {
        Grid2D g = Grid2D.rectangle(6, 5);
        int idx = g.index(1, 1);
        byte before = g.cellTypeAt(idx);
        assertTrue(g.setFireBlocked(idx, true));
        assertFalse(g.setFireBlocked(idx, true));
        assertFalse(g.isPassable(idx));
        assertEquals(before, g.cellTypeAt(idx));
        assertEquals(Grid2D.FLOOR, g.cellTypeAt(idx));
        assertTrue(g.setFireBlocked(idx, false));
        assertTrue(g.isPassable(idx));
    }

    @Test
    @DisplayName("TC-UT-039 出口是共享 exitId 的 cell 集合，且必须邻接可通行 cell")
    void exitCellsShareId() {
        Grid2D g = Grid2D.rectangle(10, 10);
        List<int[]> cells = new ArrayList<int[]>();
        cells.add(new int[]{9, 4});
        cells.add(new int[]{9, 5});
        g.markExitCells("exit-east", cells);
        assertEquals(Grid2D.EXIT, g.cellTypeAt(9, 4));
        assertEquals(Grid2D.EXIT, g.cellTypeAt(9, 5));
        assertEquals("exit-east", g.exitIdAt(g.index(9, 4)));
        assertEquals(g.exitIndexAt(g.index(9, 4)), g.exitIndexAt(g.index(9, 5)));
        assertEquals(Arrays.asList("exit-east"), g.exitIds());
        assertNull(g.firstInvalidExit());
    }

    @Test
    @DisplayName("AC-06-07 / CFG-013 出口 cell 不邻接可通行 cell 时可检出")
    void isolatedExitDetected() {
        Grid2D g = new Grid2D(5, 5); // 全 impassable
        List<int[]> cells = new ArrayList<int[]>();
        cells.add(new int[]{0, 0});
        g.markExitCells("isolated", cells);
        assertEquals("isolated", g.firstInvalidExit());
    }

    @Test
    @DisplayName("AC-01-06 网格硬上限 500×500 不可突破")
    void hardGridLimit() {
        assertThrows(IllegalArgumentException.class, () -> new Grid2D(501, 10));
        assertThrows(IllegalArgumentException.class, () -> new Grid2D(10, 0));
        assertEquals(500, Grid2D.HARD_MAX_NX);
        assertEquals(500, Grid2D.HARD_MAX_NY);
    }

    @Test
    @DisplayName("§6.2.9 可通行 cell 枚举按 iy*nx+ix 升序")
    void passableIndexOrder() {
        Grid2D g = Grid2D.rectangle(4, 4);
        int[] idx = g.passableCellIndices();
        assertEquals(4, idx.length); // 内部 2×2
        for (int i = 1; i < idx.length; i++) {
            assertTrue(idx[i] > idx[i - 1]);
        }
        assertEquals(g.index(1, 1), idx[0]);
    }
}
