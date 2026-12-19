package dev.mapframe3d.client;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class BoardShellTest {
    private static BoardShell box(int floor, int holeX, int holeZ) {
        var shell = new BoardShell(floor, 3);
        for (int z = -1; z <= 1; z++) for (int x = -1; x <= 1; x++) {
            var walls = new BitSet();
            walls.set(3, 6);
            if (x == 0 && z == 0 || x == holeX && z == holeZ) walls.clear(4);
            shell.column(x, z, walls, 3);
        }
        shell.connect();
        return shell;
    }

    @Test void sealedCubeHas54FacesAcrossNegativeChunkBoundaries() {
        var shell = box(0, 2, 2);
        int total = 0;
        for (int x = -1; x <= 1; x++) for (int y = 0; y <= 2; y++) for (int z = -1; z <= 1; z++) {
            if (x == 0 && y == 1 && z == 0) continue;
            for (int delta : new int[]{-1,1}) {
                if (shell.exterior(x + delta, y, z)) total++;
                if (shell.exterior(x, y + delta, z)) total++;
                if (shell.exterior(x, y, z + delta)) total++;
            }
        }
        assertEquals(54, total);
        assertFalse(shell.exterior(0, 1, 0));
        assertTrue(box(0, 1, 0).exterior(0, 1, 0));
        assertFalse(box(0, 1, 1).exterior(0, 1, 0));
        assertTrue(box(1, 2, 2).exterior(0, 1, 0));
    }

    @Test void verticalIntervalsMatchReferenceFloodAcrossTileSeamsAndHoles() {
        int width = 10, height = 15, depth = 9;
        Random random = new Random(79);
        for (int trial = 0; trial < 50; trial++) {
            var board = new BoardShell(0, height);
            boolean[][][] open = new boolean[width][height][depth];
            var exterior = new HashSet<List<Integer>>();
            var queue = new ArrayDeque<List<Integer>>();
            for (int x = 0; x < width; x++) for (int z = 0; z < depth; z++) {
                var walls = new BitSet();
                boolean gap = random.nextInt(25) == 0;
                for (int y = 0; y < height; y++) {
                    if (!gap && random.nextBoolean()) walls.set(y);
                    else {
                        open[x][y][z] = true;
                        if (gap || x == 0 || x == width-1 || z == 0 || z == depth-1 || y == 0 || y == height-1)
                            queue.add(List.of(x,y,z));
                    }
                }
                if (!gap) board.column(x + 123, z - 4, walls, 0);
            }
            board.connect();
            while (!queue.isEmpty()) {
                var pos = queue.remove();
                int x = pos.get(0), y = pos.get(1), z = pos.get(2);
                if (x < 0 || x >= width || y < 0 || y >= height || z < 0 || z >= depth
                    || !open[x][y][z] || !exterior.add(pos)) continue;
                for (int d : new int[]{1,-1}) {
                    queue.add(List.of(x+d,y,z));
                    queue.add(List.of(x,y+d,z));
                    queue.add(List.of(x,y,z+d));
                }
            }
            for (int x = 0; x < width; x++) for (int z = 0; z < depth; z++) for (int y = 0; y < height; y++)
                assertEquals(exterior.contains(List.of(x,y,z)), board.exterior(x + 123, y, z - 4));
        }
    }
}
