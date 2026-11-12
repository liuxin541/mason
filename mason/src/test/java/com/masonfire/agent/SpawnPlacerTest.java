package com.masonfire.agent;

import com.masonfire.config.ConfigException;
import com.masonfire.grid.Grid2D;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class SpawnPlacerTest {

    private Grid2D rect(int nx, int ny) {
        return Grid2D.rectangle(nx, ny);
    }

    @Test
    void random_sameSeed_sameResult() throws ConfigException {
        Grid2D g = rect(10, 10);
        int[] a1 = SpawnPlacer.place(g, 8, "random", null, 12345, 2);
        int[] a2 = SpawnPlacer.place(g, 8, "random", null, 12345, 2);
        assertArrayEquals(a1, a2);
    }

    @Test
    void random_countZero_returnsEmpty() throws ConfigException {
        Grid2D g = rect(6, 6);
        int[] r = SpawnPlacer.place(g, 0, "random", null, 1, 2);
        assertEquals(0, r.length);
    }

    @Test
    void random_allCellsPassable() throws ConfigException {
        Grid2D g = rect(6, 6);
        int[] r = SpawnPlacer.place(g, 4, "random", null, 42, 1);
        for (int cell : r) {
            assertTrue(g.isStaticallyPassable(cell), "cell " + cell + " must be passable");
        }
    }

    @Test
    void random_capacityOverflow_throwsCgf010() {
        Grid2D g = rect(4, 4); // 内部 2x2 = 4 个可通行 cell，cellCapacity=1 → 容量 4
        ConfigException ex = assertThrows(ConfigException.class,
                () -> SpawnPlacer.place(g, 5, "random", null, 1, 1));
        assertEquals("CFG-010", ex.code());
    }

    @Test
    void explicit_lengthMismatch_throwsCgf001() {
        Grid2D g = rect(6, 6);
        List<int[]> cells = Collections.singletonList(new int[]{1, 1});
        ConfigException ex = assertThrows(ConfigException.class,
                () -> SpawnPlacer.place(g, 3, "explicit", cells, 1, 2));
        assertEquals("CFG-001", ex.code());
    }

    @Test
    void explicit_impassableCell_throwsCgf001() {
        Grid2D g = rect(6, 6);
        // (0,0) 是边界墙
        List<int[]> cells = Arrays.asList(new int[]{0, 0});
        ConfigException ex = assertThrows(ConfigException.class,
                () -> SpawnPlacer.place(g, 1, "explicit", cells, 1, 2));
        assertEquals("CFG-001", ex.code());
    }

    @Test
    void explicit_ok() throws ConfigException {
        Grid2D g = rect(6, 6);
        List<int[]> cells = Arrays.asList(new int[]{1, 1}, new int[]{1, 2});
        int[] r = SpawnPlacer.place(g, 2, "explicit", cells, 1, 2);
        assertEquals(2, r.length);
        assertEquals(g.index(1, 1), r[0]);
        assertEquals(g.index(1, 2), r[1]);
    }

    @Test
    void agentId_format() {
        assertEquals("agent-0000", AgentRecords.agentId(0));
        assertEquals("agent-0042", AgentRecords.agentId(42));
        assertEquals("agent-1234", AgentRecords.agentId(1234));
    }
}
