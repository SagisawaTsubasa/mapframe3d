package dev.mapframe3d.client;

import dev.mapframe3d.Terrain;
import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class SnapshotTest {
    @TempDir Path root;
    private final Terrain.Key key = new Terrain.Key(UUID.randomUUID(), "minecraft:overworld", -4, 0);
    private final Terrain frame = new Terrain(key, new byte[]{23, 7});

    @Test void shellKeepsAllSixFacesCavesAndDetails() {
        byte[] cells = new byte[4096];
        Arrays.fill(cells, (byte) Outline.SOLID);
        assertEquals(4096 - 14 * 14 * 14, Outline.extract(cells).cardinality());
        int center = 8 * 256 + 8 * 16 + 8;
        cells[center] = Outline.EMPTY;
        var shell = Outline.extract(cells);
        assertFalse(shell.get(center));
        for (int offset : new int[]{1,-1,16,-16,256,-256}) assertTrue(shell.get(center + offset));
        cells[center] = Outline.DETAIL;
        assertTrue(Outline.extract(cells).get(center));
    }

    @Test void reloadRequiresSameWorldDimensionAndVersion() throws Exception {
        var cache = new SnapshotStore(root);
        var bits = BitSet.valueOf(new long[]{123456});
        cache.save(frame, bits);
        assertEquals(bits, new SnapshotStore(root).load(frame));
        assertNull(cache.load(new Terrain(key, new byte[]{23, 8})));
        assertNull(cache.load(new Terrain(new Terrain.Key(UUID.randomUUID(), key.dimension(), -4, 0), frame.data())));
        assertNull(cache.load(new Terrain(new Terrain.Key(key.world(), "mod:../../a", -4, 0), frame.data())));
        Files.write(cache.file(key), new byte[]{0});
        assertNull(cache.load(frame));
    }

    @Test void confirmationChecksActualBytesBeforeSuppressingServerDelivery() throws Exception {
        var cache = new SnapshotStore(root);
        var mask = BitSet.valueOf(new long[]{100});
        cache.save(frame, mask);
        var entry = cache.confirmed(key, frame.version());
        assertArrayEquals(frame.data(), entry.frame().data());
        assertEquals(mask, entry.outline());
        assertNull(cache.confirmed(key, frame.version()+1));
        var path = cache.file(key);
        byte[] image;
        try (var gzip = new java.util.zip.GZIPInputStream(Files.newInputStream(path))) {
            image = gzip.readAllBytes();
        }
        // Same version in the header and correct gzip CRC, but a different saved frame.
        image[image.length - 6] ^= 1;
        try (var gzip = new java.util.zip.GZIPOutputStream(Files.newOutputStream(path))) {
            gzip.write(image);
        }
        assertNull(cache.confirmed(key, frame.version()));
    }

    @Test void optionalCleanupOnlyRemovesSnapshotsOlderThanSevenDays() throws Exception {
        var cache = new SnapshotStore(root);
        cache.save(frame, new BitSet());
        Instant now = Instant.now();
        var path = cache.file(key);
        Files.setLastModifiedTime(path, FileTime.from(now.minus(Duration.ofDays(8))));
        cache.clean(() -> false, now);
        assertTrue(Files.exists(path));
        assertNotNull(cache.load(frame));
        cache.clean(() -> true, now);
        assertTrue(Files.exists(path));
        cache.clean(() -> true, now.plus(Duration.ofDays(8)));
        assertFalse(Files.exists(path));
    }
}
