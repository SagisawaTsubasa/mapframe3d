package dev.mapframe3d;

import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class BoardProgressTest {
    @Test void averagesMapsNotChunksAndReopensOnExpansion() {
        var progress = new BoardProgress();
        var a = new Area("d", -128, 0, 0, 0, 128);
        var b = new Area("d", 1, 0, 0, 0, 128);
        TerrainPush.coverage(UUID.randomUUID(), a, key -> progress.arrived(a, key.x(), key.z()));
        assertTrue(progress.update(List.of(a)));
        assertEquals(15, progress.signal());
        assertTrue(progress.update(List.of(a, b)));
        assertEquals(7, progress.signal());
        for (int i = 0; i < 2; i++) progress.arrived(b, -4, -4);
        progress.arrived(b, -5, -4);
        assertEquals(1.0 / 72, progress.fraction(b));
        assertFalse(progress.update(List.of(a, b)));
        TerrainPush.coverage(UUID.randomUUID(), b, key -> {
            if (key.x() != 4 || key.z() != 3) progress.arrived(b, key.x(), key.z());
        });
        progress.update(List.of(a, b));
        assertEquals(14, progress.signal());
        progress.arrived(b, 4, 3);
        progress.update(List.of(a, b));
        assertEquals(15, progress.signal());
        progress.remove(b);
        assertEquals(0, progress.fraction(b));
        assertFalse(progress.update(List.of(a)));
        assertTrue(progress.update(List.of()));
        assertEquals(0, progress.signal());
    }
}
