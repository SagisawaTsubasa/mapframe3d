package dev.mapframe3d.client;

import com.mojang.blaze3d.vertex.*;
import dev.mapframe3d.Area;
import dev.mapframe3d.BoardMembers;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import org.joml.Vector3f;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class RenderTest {
    @Test void firstTransparentSortDoesNotBlockOrPublishAnOldView() {
        var centers = new Vector3f[8192];
        for (int i = 0; i < centers.length; i++) centers[i] = new Vector3f(i, 0, 0);
        var pending = new java.util.ArrayDeque<Runnable>();
        for (var eye : List.of(new Vector3f(), new Vector3f(9000,0,0))) {
            var order = new QuadOrder(centers,null,VertexFormat.IndexType.SHORT,new Vector3f(),1/128f);
            order.prepare(pending::add);
            assertFalse(order.ready());
            pending.remove().run();
            assertTrue(order.ready());
            assertArrayEquals(VertexSorting.byDistance(eye).sort(centers),order.permutation(eye));
        }
        var retired = new QuadOrder(centers,null,VertexFormat.IndexType.SHORT,new Vector3f(),1/128f);
        retired.prepare(pending::add);
        retired.cancel();
        pending.remove().run();
        assertThrows(IllegalStateException.class, () -> retired.permutation(new Vector3f()));
    }

    @Test void distancePassesMatchVanillaAcrossCameraMovesAndTies() {
        var random = new java.util.Random(7063);
        var centers = new Vector3f[23017];
        var sorter = new QuadOrder.DistanceOrder(centers.length);
        for (int i = 0; i < centers.length; i++)
            centers[i] = i % 4 == 0 ? new Vector3f(0,0,0)
                : new Vector3f(random.nextFloat(-8,8), random.nextFloat(0,3), random.nextFloat(-8,8));
        for (var eye : List.of(new Vector3f(), new Vector3f(-3.5f,0.75f,1), new Vector3f(512,100,128))) {
            assertArrayEquals(VertexSorting.byDistance(eye).sort(centers), sorter.sort(centers, eye));
        }
    }

    @Test void reEnablingCleanupWithoutAnotherPacketSchedulesFreshSweep() {
        var cleanup = new TerrainRenderer.Cleanup();
        assertNull(cleanup.update(false));
        var first = cleanup.update(true);
        assertTrue(first.getAsBoolean());
        assertNull(cleanup.update(true));
        assertNull(cleanup.update(false));
        assertFalse(first.getAsBoolean());
        var second = cleanup.update(true);
        assertFalse(first.getAsBoolean());
        assertTrue(second.getAsBoolean());
    }

    @Test void seamWaitsForEveryMeshAtTheTargetLevel() {
        assertFalse(TerrainRenderer.complete(64, 63, 63, 0, 0, false));
        assertFalse(TerrainRenderer.complete(64, 64, 63, 0, 0, false));
        assertFalse(TerrainRenderer.complete(64, 64, 64, 2, 0, false));
        assertFalse(TerrainRenderer.complete(64, 64, 64, 0, 0, true));
        assertTrue(TerrainRenderer.complete(64, 64, 64, 0, 0, false));
        assertTrue(TerrainRenderer.complete(64, 64, 64, 2, 2, false));
    }

    @Test void slicedHeightPreservesScaleAndClipsTheIntersectedCell() {
        assertEquals(0, BoardGeometry.height(2F / 128, 128, 4));
        assertEquals(1F / 128, BoardGeometry.height(5F / 128, 128, 4));
        assertEquals(12F / 128, BoardGeometry.height(12F / 128, 128, 0));
    }

    // Same non-16-aligned geometry as TerrainViewTest's STRADDLE: area [4037,4165)
    // straddles chunk 252 (origin 4032) on the left and chunk 260 on the right.
    private static final Area STRADDLE = new Area("minecraft:overworld", 4101, 4096, 0, -64, 384);

    @Test void seamContextHashTracksOwnSnapshotsAtChunkGranularity() {
        // Chunk 252's origin (4032) lies outside the area, so the cell-level routing
        // query misses the slot entirely — the chunk-level own lookup must still feed
        // the key, or a seam rebuild would silently reload stale geometry from disk.
        var chunks = new Long2ObjectOpenHashMap<Snapshot>();
        chunks.put(ChunkPos.asLong(252, 256), new Snapshot(7, -64, null, new java.util.BitSet(), Map.of()));
        long before = TerrainRenderer.contextHash(chunks, STRADDLE, null, new ChunkPos(253, 256), 1);
        chunks.put(ChunkPos.asLong(252, 256), new Snapshot(8, -64, null, new java.util.BitSet(), Map.of()));
        long after = TerrainRenderer.contextHash(chunks, STRADDLE, null, new ChunkPos(253, 256), 1);
        assertNotEquals(before, after, "a straddled slot's own snapshot must enter the content key");
        // FOG draws fog faces while a missing snapshot is open air; both carry version 0,
        // so only the presence bit can tell them apart.
        chunks.put(ChunkPos.asLong(252, 256), Snapshot.FOG);
        long fog = TerrainRenderer.contextHash(chunks, STRADDLE, null, new ChunkPos(253, 256), 1);
        chunks.remove(ChunkPos.asLong(252, 256));
        long absent = TerrainRenderer.contextHash(chunks, STRADDLE, null, new ChunkPos(253, 256), 1);
        assertNotEquals(fog, absent, "FOG and a missing snapshot must not share a key");
        // Regression guard: fully aligned areas keep tracking own versions as well.
        var aligned = new Area("minecraft:overworld", 4096, 4096, 0, -64, 384);
        chunks.put(ChunkPos.asLong(255, 255), new Snapshot(7, -64, null, new java.util.BitSet(), Map.of()));
        long a1 = TerrainRenderer.contextHash(chunks, aligned, null, new ChunkPos(256, 256), 1);
        chunks.put(ChunkPos.asLong(255, 255), new Snapshot(9, -64, null, new java.util.BitSet(), Map.of()));
        long a2 = TerrainRenderer.contextHash(chunks, aligned, null, new ChunkPos(256, 256), 1);
        assertNotEquals(a1, a2, "aligned slots keep tracking own snapshot versions");
    }

    @Test void repeatedTransparentCentersPreserveEveryIndexAndTieAcrossCameraMoves() {
        for (int count : new int[]{12,23010}) {
            var centers = new Vector3f[count];
            for (int i=0; i<count; i++) centers[i] = new Vector3f((i/2)%11,0,(i/2)%3);
            var layer = new BoardGeometry.Layer(3,16,new byte[count*64],centers,null).prepareUpload();
            var type = VertexFormat.IndexType.least(count*4);
            var order = new QuadOrder(layer.centers(),layer.starts(),type,new Vector3f(),1/128f);
            assertEquals(count/2,order.keys());
            assertEquals(count,order.quads());
            assertEquals(count*6*type.bytes,order.indexBytes());
            try (var bytes = new ByteBufferBuilder(1024)) {
                for (var eye : List.of(new Vector3f(5,0,1),new Vector3f(-1,0,1),new Vector3f(100,0,-1))) {
                    int[] expected = VertexSorting.byDistance(eye).sort(centers);
                    try (var indices = order.indices(bytes,eye)) {
                        var data = indices.byteBuffer();
                        if (type == VertexFormat.IndexType.SHORT) assertQuadOrder(data,expected);
                        else {
                            var actual = data.asIntBuffer();
                            int[] pattern = {0,1,2,2,3,0};
                            for (int q : expected) for (int v : pattern) assertEquals(4*q+v,actual.get());
                            assertFalse(actual.hasRemaining());
                        }
                    }
                }
            }
        }
    }

    @Test void boardWideSortInterleavesMemberChunksFarToNear() {
        // Two member chunks of one board: A carries the far and near quads, B the middle
        // two. The merged far-to-near order must interleave the pieces, not concatenate
        // them: south eye sees A0, B0, A1, B1; north eye the exact reverse.
        var a = new MeshData.SortState(
            new Vector3f[]{new Vector3f(0, 0, 0.9F), new Vector3f(0, 0, 0.25F)}, VertexFormat.IndexType.SHORT);
        var b = new MeshData.SortState(
            new Vector3f[]{new Vector3f(0, 0, 0.5F), new Vector3f(0, 0, 0.1F)}, VertexFormat.IndexType.SHORT);
        var south = new Vector3f(0, 0, -1);
        try (var bytes = new ByteBufferBuilder(256)) {
            var order = new QuadOrder(List.of(
                new QuadOrder.Piece(a, 0, 0, 0),
                new QuadOrder.Piece(b, 8, 0, 0)), VertexFormat.IndexType.SHORT, south, 1F / 128);
            assertEquals(4, order.quads());
            assertEquals(48, order.indexBytes());
            try (var indices = order.indices(bytes, south)) {
                assertQuadOrder(indices.byteBuffer(), 0, 2, 1, 3);
            }
            var north = new Vector3f(south).add(0, 0, 3);
            try (var indices = order.indices(bytes, north)) {
                assertQuadOrder(indices.byteBuffer(), 3, 1, 2, 0);
            }
        }
    }

    private static void assertQuadOrder(java.nio.ByteBuffer indices, int... quads) {
        for (int i = 0; i < quads.length; i++) {
            int base = quads[i] * 4;
            assertEquals((short) base, indices.getShort(i * 12));
            assertEquals((short) (base + 1), indices.getShort(i * 12 + 2));
            assertEquals((short) (base + 2), indices.getShort(i * 12 + 4));
            assertEquals((short) (base + 2), indices.getShort(i * 12 + 6));
            assertEquals((short) (base + 3), indices.getShort(i * 12 + 8));
            assertEquals((short) base, indices.getShort(i * 12 + 10));
        }
    }

    @Test void boardWideResortWaitsForEyeToLeaveTheThreshold() {
        var state = new MeshData.SortState(new Vector3f[]{new Vector3f(0.5F, 0, 0.5F)},
            VertexFormat.IndexType.SHORT);
        var eye = new Vector3f(0.5F, 0, -1);
        try (var bytes = new ByteBufferBuilder(64)) {
            var order = new QuadOrder(List.of(new QuadOrder.Piece(state, 0, 0, 0)),
                VertexFormat.IndexType.SHORT, eye, 1F / 128);
            assertFalse(order.moved(eye));
            var small = new Vector3f(eye).add(0, 0, 1F / 256);
            assertFalse(order.moved(small));
            var full = new Vector3f(eye).add(0, 0, 1F / 128);
            assertTrue(order.moved(full));
            order.sortedAt(full);
            assertFalse(order.moved(full));
        }
    }

    @Test void fluidVertexKeepsSectionOffsetAndClipsToMapEdge() {
        assertEquals(16.5F, FluidVertices.coordinate(0.5F, 16, 1, 1));
        assertEquals(51.0F, FluidVertices.coordinate(1.0F, 16, 3, 3));
        assertEquals(128.0F, FluidVertices.coordinate(11.0F, 42, 3, 2));
    }

    @Test void fluidWritesScaledVerticesAcrossSectionsAndAtClippedEdges() {
        for (int width = 128; width <= 2048; width *= 2) {
            var grid = new Sampling(width, 383, 3);
            try (var bytes = new ByteBufferBuilder(64)) {
                var builder = new BufferBuilder(bytes, VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION);
                int end = grid.columns() - 1;
                int top = grid.rows() - 1;
                for (int x : new int[]{15, 16, 32, end}) {
                    var fluid = new FluidVertices(builder, grid, new BlockPos(x, top, end));
                    fluid.addVertex((x & 15) + 1, (top & 15) + 0.5F, (end & 15) + 1);
                }
                try (var mesh = builder.buildOrThrow()) {
                    var vertices = mesh.vertexBuffer();
                    for (int x : new int[]{48, 51, 99, width}) {
                        assertEquals((float)x / width, vertices.getFloat());
                        assertEquals(382F / width, vertices.getFloat());
                        assertEquals(1F, vertices.getFloat());
                    }
                }
            }
        }
    }

    @Test void vertexSpaceIsMiniatureBeforeVanillaFog() {
        for (int width = 128; width <= 2048; width *= 2) {
            var grid = new Sampling(width, 384, 3);
            int edge = grid.columns() - 1;
            float end = FluidVertices.coordinate((edge & 15) + 1, edge, grid.step(), grid.span(edge));
            assertEquals(1.0F, end * grid.scale());
            assertEquals(384.0F / width, grid.height() * grid.scale());
        }
    }

    @Test void sliceIncludesNewBottomAndSkipsHiddenCells() {
        var mask = new java.util.BitSet();
        mask.set(0);
        mask.set(3 * 256 + 7);
        var snapshot = new Snapshot(0, -64, null, mask, java.util.Map.of());
        var points = new java.util.ArrayList<String>();
        new Sampling(128, 382, 1).visit(16, 0, -62, snapshot, (x,y,z) -> points.add(x + "," + y + "," + z));
        assertEquals(257, points.size());
        assertTrue(points.contains("23,1,0"));
        assertTrue(points.contains("16,0,0"));
    }

    @Test void stageLadderRestartsCoarseAndAdvancesOneLevelPerPass() {
        int[] ladder = {3, 2, 1};
        assertEquals(3, TerrainRenderer.nextStage(ladder, 0, 1), "no mesh starts at the coarsest stage");
        assertEquals(3, TerrainRenderer.nextStage(ladder, 0, 3));
        assertEquals(2, TerrainRenderer.nextStage(ladder, 3, 1), "coarse chunk advances one finer level");
        assertEquals(1, TerrainRenderer.nextStage(ladder, 2, 1));
        assertEquals(3, TerrainRenderer.nextStage(ladder, 1, 1), "dirty at target restages (context changed)");
        assertEquals(3, TerrainRenderer.nextStage(ladder, 1, 3), "finer chunk restarts coarse for a coarser target");
        assertEquals(1, TerrainRenderer.nextStage(new int[]{1}, 0, 1), "a single-stage ladder goes straight to the target");
    }

    @Test void boardIndexRoutesAcrossMemberAreas() {
        UUID board = UUID.randomUUID();
        long tile = new BlockPos(7, -40, 8).asLong();
        var members = Map.of(board, new BoardMembers(board, 1, BlockPos.ZERO, 0, "minecraft:overworld", 0, 0, 384,
            new long[]{tile, 99}, new int[]{0, 128}, new int[]{0, 0}));
        var index = new BoardIndex(tile, "minecraft:overworld", members);
        assertEquals(2, index.memberCount());
        assertTrue(index.contains(0, 0));
        assertTrue(index.contains(63, 0));
        assertTrue(index.contains(64, 0));
        assertTrue(index.contains(191, 0));
        assertTrue(index.near(64, 0, 32));
        assertFalse(index.contains(-65, 0));
        assertFalse(index.contains(192, 0));
        assertFalse(index.contains(0, -65));
        assertFalse(new BoardIndex(tile, "minecraft:the_nether", members).contains(0, 0));
    }

    @Test void boardFrameCarryMovesOnlyXAndZOfOffsetPieces() {
        // Positions xyzw per vertex: the anchor piece (offset 0,0) stays untouched, the east
        // piece gains +1 x, the north piece loses 1 z. Y never moves (boards sit level).
        var bytes = java.nio.ByteBuffer.allocateDirect(4 * 4 * 4 * 3).order(java.nio.ByteOrder.nativeOrder());
        var frame = bytes.asFloatBuffer();
        for (int v = 0; v < 12; v++) {
            frame.put(v * 4, 0.25F);
            frame.put(v * 4 + 1, 0.5F);
            frame.put(v * 4 + 2, 0.75F);
        }
        TerrainRenderer.carryIntoBoardFrame(frame, 4, 0, 4, 0F, 0F);
        TerrainRenderer.carryIntoBoardFrame(frame, 4, 4, 4, 1F, 0F);
        TerrainRenderer.carryIntoBoardFrame(frame, 4, 8, 4, 0F, -1F);
        for (int v = 0; v < 4; v++) {
            assertEquals(0.25F, frame.get(v * 4));
            assertEquals(0.75F, frame.get(v * 4 + 2));
        }
        for (int v = 4; v < 8; v++) {
            assertEquals(1.25F, frame.get(v * 4));
            assertEquals(0.5F, frame.get(v * 4 + 1));
            assertEquals(0.75F, frame.get(v * 4 + 2));
        }
        for (int v = 8; v < 12; v++) {
            assertEquals(0.25F, frame.get(v * 4));
            assertEquals(0.5F, frame.get(v * 4 + 1));
            assertEquals(-0.25F, frame.get(v * 4 + 2));
        }
    }

    @Test void seamRadiusFollowsTheStageStep() {
        assertEquals(8, TerrainRenderer.seamRadius(64), "the coarsest reachable step (8*8) reaches 8 chunks");
        assertEquals(1, TerrainRenderer.seamRadius(3), "default ladder head");
        assertEquals(1, TerrainRenderer.seamRadius(1), "full detail");
    }

    @Test void seamBandCoversNeighborChunkColumnsIncludingNegatives() {
        // My chunks span [-64,64) with origins -4..3. An east member [64,192) reopens the
        // origins 2..3, a west member [-192,-64) reopens -4..-3; anything farther keeps its
        // compiled mesh. Bands are chunk origins within radius steps of the lost rectangle;
        // radius 2 pins the arithmetic-shift flooring on negative coordinates.
        var east = new BoardIndex.Member(64, -64, 192, 64);
        assertTrue(TerrainRenderer.inSeamBand(new ChunkPos(2, 0), east, 2));
        assertTrue(TerrainRenderer.inSeamBand(new ChunkPos(3, 5), east, 2));
        assertFalse(TerrainRenderer.inSeamBand(new ChunkPos(1, 0), east, 2));
        assertFalse(TerrainRenderer.inSeamBand(new ChunkPos(3, -112), east, 2));
        var west = new BoardIndex.Member(-192, -64, -64, 64);
        assertTrue(TerrainRenderer.inSeamBand(new ChunkPos(-4, 0), west, 2));
        assertTrue(TerrainRenderer.inSeamBand(new ChunkPos(-3, 0), west, 2));
        assertFalse(TerrainRenderer.inSeamBand(new ChunkPos(-2, 0), west, 2));
        assertFalse(TerrainRenderer.inSeamBand(new ChunkPos(-4, 112), west, 2));
    }

    @Test void seamBandRadiusScalesWithTheDependencyRadius() {
        // Radius 1 covers only the directly adjacent column (the default config's band);
        // radius 8 reaches the far band of the coarsest config (step 64).
        var east = new BoardIndex.Member(64, -64, 192, 64);
        assertTrue(TerrainRenderer.inSeamBand(new ChunkPos(3, 0), east, 1));
        assertFalse(TerrainRenderer.inSeamBand(new ChunkPos(2, 0), east, 1));
        assertTrue(TerrainRenderer.inSeamBand(new ChunkPos(4, 0), east, 8));
        assertTrue(TerrainRenderer.inSeamBand(new ChunkPos(-4, 0), east, 8));
        assertFalse(TerrainRenderer.inSeamBand(new ChunkPos(-5, 0), east, 8));
    }

    @Test void boardIndexMinusReportsLostMembers() {
        UUID board = UUID.randomUUID();
        long tile = new BlockPos(7, -40, 8).asLong();
        var both = Map.of(board, new BoardMembers(board, 1, BlockPos.ZERO, 0, "minecraft:overworld", 0, 0, 384,
            new long[]{tile, 99}, new int[]{0, 128}, new int[]{0, 0}));
        var one = Map.of(board, new BoardMembers(board, 2, BlockPos.ZERO, 0, "minecraft:overworld", 0, 0, 384,
            new long[]{tile}, new int[]{0}, new int[]{0}));
        var before = new BoardIndex(tile, "minecraft:overworld", both);
        var after = new BoardIndex(tile, "minecraft:overworld", one);
        assertEquals(List.of(new BoardIndex.Member(64, -64, 192, 64)), before.minus(after));
        assertTrue(after.minus(before).isEmpty(), "gaining members is handled by chunk arrivals");
        assertTrue(before.minus(before).isEmpty());
    }

    @Test void boardIndexLocatesTheOwningMemberForTheGate() {
        UUID board = UUID.randomUUID();
        long tile = new BlockPos(7, -40, 8).asLong();
        // Two members over negative ground: [-192,-64) and [-64,64) on x.
        var members = Map.of(board, new BoardMembers(board, 1, BlockPos.ZERO, 0, "minecraft:overworld", 0, 0, 384,
            new long[]{tile, 99}, new int[]{-128, 0}, new int[]{0, 0}));
        var index = new BoardIndex(tile, "minecraft:overworld", members);
        assertEquals(0, index.memberAt(-100, 0));
        assertEquals(1, index.memberAt(0, 0));
        assertEquals(1, index.memberAt(63, 63));
        assertEquals(-1, index.memberAt(-193, 0));
        assertEquals(-1, index.memberAt(64, 0));
        assertEquals(-1, index.memberAt(0, -65));
        assertEquals(tile, index.tileAt(index.memberAt(-100, 0)));
        assertEquals(99, index.tileAt(index.memberAt(10, 10)));
        assertTrue(index.contains(-100, 0));
        assertFalse(index.contains(-193, 0));
    }

    @Test void blockStatePointsAtPackagedModel() throws IOException {
        try (var state = getClass().getResourceAsStream("/assets/mapframe3d/blockstates/tile.json");
             var model = getClass().getResourceAsStream("/assets/mapframe3d/models/block/tile.json")) {
            assertNotNull(state);
            assertNotNull(model);
            assertTrue(new String(state.readAllBytes(), StandardCharsets.UTF_8).contains("mapframe3d:block/tile"));
            assertTrue(new String(model.readAllBytes(), StandardCharsets.UTF_8).contains("minecraft:block/birch_planks"));
        }
    }
}
