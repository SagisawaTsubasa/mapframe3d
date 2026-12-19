package dev.mapframe3d.client;

import dev.mapframe3d.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PreviewSurfaceTest {
    private final Terrain.Key key = new Terrain.Key(UUID.randomUUID(), "source", -1, 0);
    private final Area area = new Area("source", 51, 64, 0, -64, 384);

    @Test void partialNegativeChunkKeepsTrueHeightAndClipsToTileAndCut() {
        var faces = new ArrayList<List<Integer>>();
        PreviewSurface.Face face = (id,x,y,z,u,v) -> faces.add(List.of(id,x,y,z,u,v));
        var samples = new long[]{125L << 32 | 7, 124L << 32 | 6, 0, 130L << 32 | 5};
        assertEquals(2, PreviewSurface.visit(new TerrainPreview(key,1,2,3,samples), area, 60, face));
        assertEquals(List.of(List.of(7,0,1,0,5,8), List.of(5,5,6,8,13,16)), faces);
        faces.clear();
        var coarse = new TerrainPreview(key,1,2,4,new long[]{130L << 32 | 5});
        assertEquals(1, PreviewSurface.visit(coarse, area, 60, face));
        assertEquals(List.of(List.of(5,0,6,0,13,16)), faces);
        assertEquals(0, PreviewSurface.visit(coarse, area, 66, face));
    }
}
