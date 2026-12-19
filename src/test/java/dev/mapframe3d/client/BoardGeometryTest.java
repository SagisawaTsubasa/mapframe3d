package dev.mapframe3d.client;

import com.mojang.blaze3d.vertex.VertexFormat;
import dev.mapframe3d.Area;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.nio.*;
import java.util.*;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunkSection;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class BoardGeometryTest {
    private static BoardGeometry.Tile tile(int dx, boolean complete, boolean west) {
        int x = west ? 0 : 127;
        var area = new Area("d", dx*128+64, 64, 0, -64, 16);
        var chunks = new Long2ObjectOpenHashMap<Snapshot>();
        var walls = new BitSet();
        walls.set(((x & 15) + 16) * 16 + 3);
        chunks.put(ChunkPos.asLong((area.minX()+x)>>4,0),
            new Snapshot(1,-64,new LevelChunkSection[1],new BitSet(),Map.of(),walls));
        var bytes = ByteBuffer.allocate(4*32).order(ByteOrder.nativeOrder());
        for (int k : new int[]{0,1,3,2}) {
            bytes.putFloat(west ? 0 : 1).putFloat((3 + (k & 1)) / 128F).putFloat((1 + (k >> 1)) / 128F);
            bytes.position(bytes.position()+20);
        }
        var layer = new TerrainMesh.LayerData(0,32,4,6, VertexFormat.Mode.QUADS,VertexFormat.IndexType.SHORT,
            bytes.array(), new long[]{QuadCells.pack(x,3,1) | QuadCells.FULL});
        return new BoardGeometry.Tile(dx,0,new TileVolume(area,1,chunks), List.of(layer), complete);
    }

    private static List<BoardGeometry.Layer> build(int floor, BoardGeometry.Tile... tiles) {
        return new BoardGeometry(List.of(tiles),floor,Set.of(),true,new HashMap<>()).build();
    }

    @Test void lateNeighborClosesOnlyItsSeamAndRemovalRestoresOriginalBytes() {
        var first = tile(-1,true,false);
        var joining = tile(0,false,true);
        var complete = tile(0,true,true);
        var third = tile(-2,true,true);
        var before = build(0,first,third).getFirst();
        assertEquals(8,before.count());
        assertEquals(12,build(0,first,joining,third).getFirst().count());
        assertEquals(4,build(0,first,complete,third).getFirst().count());
        assertArrayEquals(before.bytes(),build(0,first,third).getFirst().bytes());
        assertEquals(8,build(0,first,third).getFirst().count());
    }

    @Test void cutRestoresAndDoesNotMoveSharedSnapshotBytes() {
        var original = tile(0,true,true);
        var base = build(0,original).getFirst();
        assertTrue(build(4,original).isEmpty());
        var raised = build(2,original).getFirst();
        assertEquals(1F/128, ByteBuffer.wrap(raised.bytes()).order(ByteOrder.nativeOrder()).getFloat(4));
        assertArrayEquals(base.bytes(),build(0,original).getFirst().bytes());
    }

    @Test void fluidInsetAndBothWindingsOfBoundaryAreRecognized() {
        var vertices = ByteBuffer.allocate(32*4).order(ByteOrder.nativeOrder());
        var grid = new Sampling(128,16,3);
        long owner = QuadCells.pack(42,0,0) | QuadCells.FLUID;
        for (int q : new int[]{0,1}) {
            for (int v = 0; v < 4; v++) {
                int b = v*32, k = q == 0 ? v : 3-v;
                vertices.putFloat(b, (128-0.002F)/128);
                vertices.putFloat(b+4, (k & 1)*3F/128);
                vertices.putFloat(b+8, (k >> 1)*3F/128);
            }
            assertEquals(1,BoardGeometry.face(vertices,32,0,owner,grid));
            vertices.putFloat(0,0.98F);
            assertEquals(0,BoardGeometry.face(vertices,32,0,owner,grid));
        }
    }
}
