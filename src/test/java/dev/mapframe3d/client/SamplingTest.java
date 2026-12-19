package dev.mapframe3d.client;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class SamplingTest {
    @Test void selectsOneStepAtBothViewDistanceBoundaries() {
        assertEquals(1, Sampling.select(4.99, 10, 1, 2, 3));
        assertEquals(2, Sampling.select(5, 10, 1, 2, 3));
        assertEquals(2, Sampling.select(9.99, 10, 1, 2, 3));
        assertEquals(3, Sampling.select(10, 10, 1, 2, 3));
        assertEquals(1, Sampling.select(5.49, 11, 2, 3, 4));
        assertEquals(6, Sampling.select(5.5, 11, 2, 3, 4));
        assertEquals(8, Sampling.select(500, 10, 2, 3, 4));
    }

    @Test void mergesCubesInThreeDimensionsAndKeepsTopDetail() {
        var grid = new Sampling(128, 11, 3);
        assertEquals(2, grid.span(42));
        assertEquals(2, grid.rise(3));
        assertEquals("leaf", grid.sample(5, 0, 5, (x,y,z) -> x == 17 && z == 17 && y == 2 ? "leaf" : y == 0 ? "dirt" : null));
        assertNull(grid.sample(0, 0, 0, (x,y,z) -> null));
        assertNull(grid.sample(43, 0, 0, (x,y,z) -> "outside"));
    }

    @Test void edgesAreOwnedExactlyOnce() {
        var grid = new Sampling(128, 13, 3);
        BitSet seen = new BitSet();
        for (int x = 0; x < 128; x += 16) for (int z = 0; z < 128; z += 16)
            grid.visit(x, z, 0, null, (i,j,k) -> {
                int index = (j * grid.columns() + k) * grid.columns() + i;
                assertFalse(seen.get(index));
                seen.set(index);
            });
        assertEquals(43 * 43 * 5, seen.cardinality());
    }

    @Test void exposedFacesDecreaseForSameSolidVolume() {
        int previous = Integer.MAX_VALUE;
        int[] deltas = {1,0,0, -1,0,0, 0,1,0, 0,-1,0, 0,0,1, 0,0,-1};
        for (int step = 1; step <= 3; step++) {
            var grid = new Sampling(12, 12, step);
            Sampling.Source<Boolean> solid = (x,y,z) -> true;
            int faces = 0;
            for (int x = 0; x < grid.columns(); x++) for (int z = 0; z < grid.columns(); z++)
                for (int y = 0; y < grid.rows(); y++) for (int d = 0; d < deltas.length; d += 3)
                    if (grid.sample(x+deltas[d], y+deltas[d+1], z+deltas[d+2], solid) == null) faces++;
            System.out.printf("solid 12^3 step=%d exposed=%d%n", step, faces);
            assertEquals(6 * (12 / step) * (12 / step), faces);
            assertTrue(faces < previous);
            previous = faces;
        }
    }

    @Test void ladderIsCoarseFirstDeduplicatedAndSorted() {
        assertArrayEquals(new int[]{3, 2, 1}, Sampling.ladder(1, 2, 3));
        assertArrayEquals(new int[]{3, 1}, Sampling.ladder(1, 3, 3));
        assertArrayEquals(new int[]{3, 1}, Sampling.ladder(1, 1, 3));
        assertArrayEquals(new int[]{1}, Sampling.ladder(1, 1, 1));
        assertArrayEquals(new int[]{6, 4, 1}, Sampling.ladder(2, 2, 3));
        // Config values need not be ordered; the ladder still runs coarse to fine.
        assertArrayEquals(new int[]{4, 2, 1}, Sampling.ladder(1, 4, 2));
    }

    @Test void stepOneEmitsOnlyColumnsInsideTheMap() {
        // A non-16-aligned map [4037,4165) keeps straddle chunks: origins 4032 (local -5)
        // and 4160 (local 123). Emission clips to the map; face culling still queries
        // outside columns through TerrainView's gate.
        var grid = new Sampling(128, 384, 1);
        var mask = new java.util.BitSet();
        for (int i = 0; i < 256; i++) mask.set(65 << 8 | i); // a full layer one above floor
        var snapshot = new Snapshot(0, -64, null, mask, java.util.Map.of());
        for (int localX : new int[]{-5, 123}) for (int localZ : new int[]{-5, 123}) {
            var xs = new java.util.TreeSet<Integer>();
            var zs = new java.util.TreeSet<Integer>();
            grid.visit(localX, localZ, 0, snapshot, (x, y, z) -> { xs.add(x); zs.add(z); });
            int lo = Math.max(localX, 0), hi = Math.min(localX + 16, 128) - 1;
            assertEquals(lo, xs.getFirst(), "clipped low x at localX " + localX);
            assertEquals(hi, xs.getLast(), "clipped high x at localX " + localX);
            assertEquals(hi - lo + 1, xs.size());
            assertTrue(zs.getFirst() >= 0 && zs.getLast() < 128);
        }
        var count = new int[1];
        grid.visit(64, 64, 0, snapshot, (x, y, z) -> count[0]++);
        assertEquals(512, count[0], "interior chunk keeps the full base and outline layers");
    }
}
