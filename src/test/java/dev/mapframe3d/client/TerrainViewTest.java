package dev.mapframe3d.client;

import dev.mapframe3d.Area;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.util.Map;
import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class TerrainViewTest {
    // A non-16-aligned map area [4037,4165): chunk 252 (origin 4032) straddles the left
    // edge and chunk 260 (origin 4160) the right one, so absolute routing matters.
    private static final Area STRADDLE = new Area("minecraft:overworld", 4101, 4096, 0, -64, 384);

    private static Snapshot sentinel(int bottom) {
        return new Snapshot(0, bottom, null, new java.util.BitSet(), Map.of());
    }

    @Test void detailedCacheHitsSkipCandidateConstructionAndMissesRetainBorders() {
        var area = new Area("d", 64, 64, 0, 0, 16);
        var chunks = new Long2ObjectOpenHashMap<Snapshot>();
        var outline = new java.util.BitSet();
        outline.set(3 * 256 + 15);
        chunks.put(0L, new Snapshot(1, 0, null, outline, Map.of()));
        chunks.put(1L, Snapshot.FOG);
        var volume = new TileVolume(area,1,chunks).prepare();
        assertEquals(0, volume.take(0).length);
        var cells = volume.detailed(0);
        assertEquals(257, cells.length);
        assertEquals(QuadCells.pack(15,3,0), cells[256]);
        assertEquals(0, volume.detailed(1).length);
    }

    @Test void fogOwnerCannotOccludeTheNeighborThatContributesToItsCoarseCell() {
        var area = new Area("d", -64, -64, 0, -64, 384);
        var grid = new Sampling(area, -64, 3);
        var chunks = new Long2ObjectOpenHashMap<Snapshot>();
        chunks.put(ChunkPos.asLong(-8,-8), Snapshot.FOG);
        chunks.put(ChunkPos.asLong(-7,-8), sentinel(-64));
        chunks.put(ChunkPos.asLong(-8,-7), sentinel(-64));
        // Cell 5 starts at 15 and samples 16 and 17 too. Those voxels belong
        // to another chunk, which only emits starting at cell 6.
        assertEquals("rock", grid.sample(5, 0, 0, (x,y,z) -> x >= 16 ? "rock" : null));
        assertFalse(grid.hasOwner(area, chunks, 5, 0));
        assertFalse(grid.hasOwner(area, chunks, 0, 5));
        assertTrue(grid.hasOwner(area, chunks, 6, 0));
        assertTrue(grid.hasOwner(area, chunks, 0, 6));
        assertNull(new TileVolume(area, 3, chunks).state(5, 0, 0));
        chunks.put(ChunkPos.asLong(-8,-8), sentinel(-64));
        assertTrue(grid.hasOwner(area, chunks, 5, 0));
    }

    @Test void insideColumnsHitTheOwnSnapshotFirst() {
        var own = new Long2ObjectOpenHashMap<Snapshot>();
        var mine = sentinel(0);
        own.put(ChunkPos.asLong(4040 >> 4, 4100 >> 4), mine);
        assertSame(mine, TerrainView.chunk(own, STRADDLE, (x, z) -> sentinel(1), 4040, 4100));
    }

    @Test void insideMissesFallBackToTheNeighbor() {
        var other = sentinel(1);
        assertSame(other, TerrainView.chunk(new Long2ObjectOpenHashMap<>(), STRADDLE,
            (x, z) -> other, 4040, 4100));
    }

    @Test void outsideColumnsNeverReadTheOwnSnapshotEvenWhenItCoversThem() {
        var own = new Long2ObjectOpenHashMap<Snapshot>();
        own.put(ChunkPos.asLong(4170 >> 4, 4100 >> 4), sentinel(0));
        var other = sentinel(1);
        // x=4170 lies past the area edge (4164 is the last inside column) inside the
        // straddle chunk 260; x=4036 straddles the left edge. Both must route to the
        // member gate instead of the own map that happens to cover them.
        assertSame(other, TerrainView.chunk(own, STRADDLE, (x, z) -> other, 4170, 4100));
        assertSame(other, TerrainView.chunk(own, STRADDLE, (x, z) -> other, 4036, 4100));
    }

    @Test void outsideColumnsWithoutANeighborStayAir() {
        var own = new Long2ObjectOpenHashMap<Snapshot>();
        own.put(ChunkPos.asLong(4170 >> 4, 4100 >> 4), sentinel(0));
        assertNull(TerrainView.chunk(own, STRADDLE, null, 4170, 4100));
        assertNull(TerrainView.chunk(own, STRADDLE, null, 4036, 4100));
    }
}
