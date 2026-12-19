package dev.mapframe3d.client;

import dev.mapframe3d.Area;
import dev.mapframe3d.Terrain;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class SnapshotVersionTest {
    private final Area area = new Area("d", 64, 64, 0, -64, 384);

    @Test void producerMatchesPackagedMod() throws IOException {
        var version = SnapshotVersion.CURRENT;
        assertTrue(version.writer().matches("[0-9.]+"));
        assertTrue(version.epoch().matches("[0-9.]+"));
        try (var toml = getClass().getResourceAsStream("/META-INF/neoforge.mods.toml")) {
            assertTrue(new String(toml.readAllBytes(), StandardCharsets.UTF_8)
                .contains("version=\"" + version.writer() + "\""));
        }
    }

    @Test void onlyExplicitIncompatibilityInvalidatesOlderWriters() throws IOException {
        var bytes = new ByteArrayOutputStream();
        new SnapshotVersion("1.2", "1.1").write(new DataOutputStream(bytes), 42);
        assertTrue(new SnapshotVersion("1.3", "1.1").accepts(input(bytes), 42));
        assertFalse(new SnapshotVersion("1.3", "1.3").accepts(input(bytes), 42));
        assertFalse(new SnapshotVersion("1.3", "1.1").accepts(input(bytes), 43));
    }

    private static DataInputStream input(ByteArrayOutputStream bytes) {
        return new DataInputStream(new ByteArrayInputStream(bytes.toByteArray()));
    }

    @Test void legacyEntryIsReplacedOnDemandWithoutSweepingNeighbors(@TempDir Path dir) throws IOException {
        var store = new LodStore(dir);
        var key = new Terrain.Key(UUID.randomUUID(), "d", -2, 1);
        var path = store.file(key, 2);
        Files.createDirectories(path.getParent());
        byte[] legacy = {'M', 'F', 'L', '1'};
        Files.write(path, legacy);
        Files.write(store.file(key, 3), legacy);
        assertNull(store.readAsync(key, 2, 123).join());
        store.saveAsync(key, 2, 123, List.of());
        assertEquals(List.of(), store.readAsync(key, 2, 123).join());
        assertArrayEquals(legacy, Files.readAllBytes(store.file(key, 3)));
    }

    @Test void packPriorityAndUvRelocationInvalidateMeshesButMapOrderDoesNot() {
        var a = new AtlasLayout.Sprite("a", 0, 0, .25f, .5f);
        var b = new AtlasLayout.Sprite("b", .25f, 0, .5f, .5f);
        var moved = new AtlasLayout.Sprite("b", .5f, 0, .75f, .5f);
        var packs = List.of("x", "y");
        long layout = AtlasLayout.fingerprint(packs, Stream.of(a,b));
        assertEquals(layout, AtlasLayout.fingerprint(packs, Stream.of(b,a)));
        assertNotEquals(layout, AtlasLayout.fingerprint(packs.reversed(), Stream.of(a,b)));
        long other = AtlasLayout.fingerprint(packs, Stream.of(a,moved));
        assertNotEquals(LodStore.contentKey(1,1,0,true,52,9,area,layout),
            LodStore.contentKey(1,1,0,true,52,9,area,other));
    }

    @Test void abandonedVolumeStopsBeforeScanningChunks() {
        var volume = new TileVolume(area, 3, new Long2ObjectOpenHashMap<>());
        volume.cancelPreparation();
        assertThrows(CancellationException.class, volume::prepare);
    }
}
