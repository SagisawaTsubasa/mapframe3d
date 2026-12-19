package dev.mapframe3d.client;

import com.mojang.blaze3d.vertex.VertexFormat;
import dev.mapframe3d.Area;
import dev.mapframe3d.Terrain;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.UncheckedIOException;
import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.time.*;
import java.util.*;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class LodStoreTest {
    @TempDir Path root;
    private final Terrain.Key key = new Terrain.Key(UUID.randomUUID(), "minecraft:overworld", -4, 0);
    private final Area area = new Area("minecraft:overworld", 4096, 4096, 0, -64, 384);

    private static TerrainMesh.LayerData layer(int index, int vertexSize, int quads) {
        byte[] bytes = new byte[quads * 4 * vertexSize];
        Arrays.fill(bytes, (byte) 0xAB);
        return new TerrainMesh.LayerData(index, vertexSize, quads * 4, quads * 6,
            VertexFormat.Mode.QUADS, VertexFormat.IndexType.SHORT, bytes);
    }

    private Path waitFor(Terrain.Key key, int step) throws Exception {
        Path path = new LodStore(root).file(key, step);
        for (int i = 0; i < 500 && !Files.isRegularFile(path); i++) Thread.sleep(10);
        assertTrue(Files.isRegularFile(path), "async LOD write did not land");
        return path;
    }

    private interface BodyWriter {
        void write(DataOutputStream out) throws java.io.IOException;
    }

    private static byte[] body(BodyWriter writer) {
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(bytes)) { writer.write(out); }
        catch (java.io.IOException impossible) { throw new AssertionError(impossible); }
        return bytes.toByteArray();
    }

    @Test void immediateReversalReadsEachVersionInWriteOrder() throws Exception {
        var store = new LodStore(root);
        store.saveAsync(key, 2, 1, List.of(layer(0, 32, 2)));
        var first = store.readAsync(key, 2, 1);
        store.saveAsync(key, 2, 2, List.of(layer(0, 32, 4)));
        var second = store.readAsync(key, 2, 2);
        assertEquals(8, first.get(5, java.util.concurrent.TimeUnit.SECONDS).getFirst().vertexCount());
        assertEquals(16, second.get(5, java.util.concurrent.TimeUnit.SECONDS).getFirst().vertexCount());
        assertNull(store.readAsync(key, 2, 1).get(5, java.util.concurrent.TimeUnit.SECONDS));
    }

    @Test void saveLoadRoundTripKeepsBytesAndRejectsWrongKeys() throws Exception {
        var store = new LodStore(root);
        var layers = List.of(layer(0, 32, 2), layer(3, 52, 1));
        long contentKey = 0x1234567890ABCDEFL;
        store.saveAsync(key, 2, LodStore.pack(contentKey, layers));
        waitFor(key, 2);
        var loaded = LodStore.unpack(store.load(key, 2, contentKey));
        assertEquals(layers.size(), loaded.size());
        for (int i = 0; i < layers.size(); i++) {
            var expected = layers.get(i);
            var actual = loaded.get(i);
            assertEquals(expected.layerIndex(), actual.layerIndex());
            assertEquals(expected.vertexSize(), actual.vertexSize());
            assertEquals(expected.vertexCount(), actual.vertexCount());
            assertEquals(expected.indexCount(), actual.indexCount());
            assertEquals(expected.mode(), actual.mode());
            assertEquals(expected.indexType(), actual.indexType());
            assertArrayEquals(expected.vertices(), actual.vertices());
        }
        assertNull(store.load(key, 2, contentKey + 1), "a different content key must miss");
        assertNull(store.load(key, 1, contentKey), "a different stage step must miss");
        assertNull(store.load(new Terrain.Key(key.world(), key.dimension(), -4, 1), 2, contentKey),
            "a different chunk must miss");
    }

    @Test void corruptedOrTruncatedPayloadIsRejected() throws Exception {
        var store = new LodStore(root);
        store.saveAsync(key, 2, LodStore.pack(7, List.of(layer(0, 32, 2))));
        Path path = waitFor(key, 2);
        byte[] image = Files.readAllBytes(path);
        image[image.length - 1] ^= 0x55;
        Files.write(path, image);
        assertNull(store.load(key, 2, 7), "a flipped byte must never render");
        Files.write(path, Arrays.copyOf(image, image.length / 2));
        assertNull(store.load(key, 2, 7), "a truncated file must never render");
    }

    @Test void contentKeyMovesWithEveryInput() {
        long base = LodStore.contentKey(11, 2, -40, false, 32, 99, area);
        assertEquals(base, LodStore.contentKey(11, 2, -40, false, 32, 99, area));
        assertNotEquals(base, LodStore.contentKey(12, 2, -40, false, 32, 99, area), "version");
        assertNotEquals(base, LodStore.contentKey(11, 3, -40, false, 32, 99, area), "step");
        assertNotEquals(base, LodStore.contentKey(11, 2, -39, false, 32, 99, area), "floor");
        assertNotEquals(base, LodStore.contentKey(11, 2, -40, true, 32, 99, area), "fog");
        assertNotEquals(base, LodStore.contentKey(11, 2, -40, false, 52, 99, area), "fingerprint");
        assertNotEquals(base, LodStore.contentKey(11, 2, -40, false, 32, 100, area), "neighbor context");
        assertNotEquals(base, LodStore.contentKey(11, 2, -40, false, 32, 99,
            new Area(area.dimension(), area.x() + 1, area.z(), area.scale(), area.bottom(), area.height())), "area x");
        assertNotEquals(base, LodStore.contentKey(11, 2, -40, false, 32, 99,
            new Area(area.dimension(), area.x(), area.z(), area.scale() + 1, area.bottom(), area.height())), "area scale");
        assertNotEquals(base, LodStore.contentKey(11, 2, -40, false, 32, 99,
            new Area(area.dimension(), area.x(), area.z(), area.scale(), area.bottom() + 1, area.height())), "area bottom");
        LodStore.forget(); // bumps the session reload generation; the key must move with it
        assertNotEquals(base, LodStore.contentKey(11, 2, -40, false, 32, 99, area), "resource reload generation");
    }

    @Test void unpackRejectsDamagedStructure() {
        assertThrows(UncheckedIOException.class, () -> LodStore.unpack(body(out -> out.writeInt(-1))),
            "negative layer count");
        assertThrows(UncheckedIOException.class, () -> LodStore.unpack(body(out -> {
            out.writeInt(1); out.writeInt(0); out.writeInt(32); out.writeInt(8); out.writeInt(12);
            out.writeInt(7); out.writeInt(0); out.writeInt(-5);
        })), "negative byte length");
        assertThrows(UncheckedIOException.class, () -> LodStore.unpack(body(out -> {
            out.writeInt(1); out.writeInt(0); out.writeInt(32); out.writeInt(8); out.writeInt(12);
            out.writeInt(7); out.writeInt(0); out.writeInt(4); out.write(new byte[3]);
        })), "short payload");
        assertThrows(UncheckedIOException.class, () -> LodStore.unpack(body(out -> {
            out.writeInt(1); out.writeInt(0); out.writeInt(32); out.writeInt(8); out.writeInt(12);
            out.writeInt(7); out.writeInt(0); out.writeInt(4); out.write(new byte[4]); out.write(1);
        })), "trailing bytes");
    }

    @Test void restoreRejectsMismatchedVertexSizesLoudly() {
        // Headless detection resolves deterministically to the vanilla format, so a
        // 52-byte vertex against the 32-byte vanilla one must be refused before any
        // GPU resource is created — loudly, never rendered as garbage.
        LodStore.forget();
        var layers = List.of(layer(0, 52, 1));
        assertThrows(IllegalStateException.class, () -> TerrainMesh.restore(layers, List.of()),
            "a snapshot whose vertex size mismatches the session format must refuse loudly");
    }

    /** Counts lodStore events only; everything else stays empty. */
    private static final class CountingSink implements RenderMetrics.Sink {
        int hits, misses, saves;

        @Override public void compiled(Object mesh, Object part, net.minecraft.client.renderer.RenderType layer, int vertexCount, int indexBytes) {}
        @Override public void drawn(Object part) {}
        @Override public void resorted(Object order, int quads, int indexBytes, long nanos) {}
        @Override public void blockEntities(int rendered) {}
        @Override public void rebuildBegin(long chunkKey, int queueDepth) {}
        @Override public void rebuildDone(long chunkKey, Object mesh) {}
        @Override public void accepted(long chunkKey, int queueDepth) {}
        @Override public void displayReset(Object display, String reason) {}
        @Override public void uploaded(Object mesh, net.minecraft.client.renderer.RenderType layer, java.nio.ByteBuffer vertices,
                                       com.mojang.blaze3d.vertex.VertexFormat format, int vertexCount) {}
        @Override public void lodStore(long chunkKey, int step, boolean hit, boolean save, int bytes, long nanos) {
            if (save) saves++;
            else if (hit) hits++;
            else misses++;
        }
    }

    /** Gzips raw header bytes so damaged files can be planted on disk directly. */
    private static byte[] gzipped(byte[] raw) {
        var out = new ByteArrayOutputStream();
        try (var gz = new GZIPOutputStream(out)) { gz.write(raw); }
        catch (java.io.IOException impossible) { throw new UncheckedIOException(impossible); }
        return out.toByteArray();
    }

    /** Magic, content key, payload digest, body length — the LodStore file header. */
    private static byte[] header(long contentKey, long digest, int bytes) {
        var raw = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(raw)) {
            SnapshotVersion.CURRENT.write(out, LodStore.FORMAT);
            out.writeLong(contentKey);
            out.writeLong(digest);
            out.writeInt(bytes);
        } catch (java.io.IOException impossible) { throw new AssertionError(impossible); }
        return raw.toByteArray();
    }

    @Test void loadReportsEveryAttemptAndSavesOnlyWhenWritten() throws Exception {
        var store = new LodStore(root);
        var sink = new CountingSink();
        RenderMetrics.sink = sink;
        try {
            assertNull(store.load(key, 2, 7));
            assertEquals(1, sink.misses, "a missing file reports a miss");
            Files.createDirectories(store.file(key, 2).getParent());
            Files.write(store.file(key, 2), gzipped(header(7, 0, 0)));
            assertNull(store.load(key, 2, 8), "a wrong key must miss");
            assertEquals(2, sink.misses, "a key mismatch reports a miss");
            Files.write(store.file(key, 2), gzipped(header(7, 0, -1)));
            assertNull(store.load(key, 2, 7), "a negative body length must miss");
            assertEquals(3, sink.misses, "a bad body length reports a miss");
            Files.write(store.file(key, 2), gzipped(header(7, 0, 10)));
            assertNull(store.load(key, 2, 7), "a truncated body must miss");
            assertEquals(4, sink.misses, "a truncated body reports a miss");
            Files.write(store.file(key, 2), gzipped(header(7, 0xdead, 0)));
            assertNull(store.load(key, 2, 7), "a wrong digest must miss");
            assertEquals(5, sink.misses, "a digest mismatch reports a miss");
            store.saveAsync(key, 3, LodStore.pack(9, List.of(layer(0, 32, 1))));
            for (int i = 0; i < 500 && sink.saves == 0; i++) Thread.sleep(10);
            assertEquals(1, sink.saves, "a landed save reports exactly once");
            assertEquals(5, sink.misses, "saving never counts as a miss");
        } finally {
            RenderMetrics.sink = null;
        }
    }

    @Test void failedSavesLeaveNoTempFileBehind() throws Exception {
        var store = new LodStore(root);
        Files.createDirectories(store.file(key, 2).getParent());
        // Planting a non-empty directory where the chunk file belongs makes every replace
        // fail with DirectoryNotEmptyException (a file can never replace a directory; the
        // JDK does replace an *empty* one, verified on Windows JDK 21).
        Files.createDirectory(store.file(key, 2));
        Files.writeString(store.file(key, 2).resolve("blocked"), "y");
        var sink = new CountingSink();
        RenderMetrics.sink = sink;
        try {
            store.saveAsync(key, 2, LodStore.pack(5, List.of(layer(0, 32, 1))));
            // A read on this chunk is ordered after the failed save and its cleanup.
            assertNull(store.readAsync(key, 2, 5).get(5, java.util.concurrent.TimeUnit.SECONDS));
            var other = new Terrain.Key(key.world(), key.dimension(), -4, 5);
            store.saveAsync(other, 2, LodStore.pack(6, List.of(layer(0, 32, 1))));
            waitFor(other, 2);
            for (int i = 0; i < 500 && sink.saves < 1; i++) Thread.sleep(10);
            Path part = store.file(key, 2).resolveSibling(store.file(key, 2).getFileName() + ".tmp");
            assertFalse(Files.exists(part), "a failed write must not leave the .tmp part behind");
            assertEquals(1, sink.saves, "only the landed save counts; the failed write must not");
        } finally {
            RenderMetrics.sink = null;
        }
    }

    @Test void publishingDuringCleanupDoesNotStopTheSweepOrDeleteNewData() throws Exception {
        var store = new LodStore(root);
        Instant now = Instant.now();
        Path part = root.resolve("bake.mfl.tmp");
        Path page = root.resolve("bake.mfl");
        Files.writeString(part,"old");
        Files.setLastModifiedTime(part, FileTime.from(now.minus(Duration.ofDays(8))));
        int[] calls = {0};
        store.clean(() -> {
            if (++calls[0] == 2) try {
                Files.writeString(part,"new");
                Files.move(part,page);
            } catch (java.io.IOException failure) { throw new UncheckedIOException(failure); }
            return true;
        },now);
        assertFalse(Files.exists(part));
        assertEquals("new",Files.readString(page));
    }

    @Test void optionalCleanupOnlyRemovesLodFilesOlderThanSevenDays() throws Exception {
        var store = new LodStore(root);
        store.saveAsync(key, 2, LodStore.pack(7, List.of(layer(0, 32, 2))));
        Path path = waitFor(key, 2);
        Instant now = Instant.now();
        Files.setLastModifiedTime(path, FileTime.from(now.minus(Duration.ofDays(8))));
        store.clean(() -> false, now);
        assertTrue(Files.exists(path));
        assertNotNull(store.load(key, 2, 7), "the touch of a disk hit keeps the file warm");
        store.clean(() -> true, now);
        assertTrue(Files.exists(path));
        store.clean(() -> true, now.plus(Duration.ofDays(8)));
        assertFalse(Files.exists(path));
    }
}
