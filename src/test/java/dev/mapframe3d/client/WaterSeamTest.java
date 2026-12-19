package dev.mapframe3d.client;

import java.nio.ByteBuffer;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class WaterSeamTest {
    @Test void aFlowingCornerUsesBothTilesAndIgnoresSolidCells() {
        float a = WaterSeam.corner(.9f,.4f,-1,0);
        assertEquals(9.4f / 12, a, 1e-6);
        assertEquals(a,WaterSeam.corner(.4f,.9f,0,-1));
        assertEquals(1,WaterSeam.corner(.4f,.3f,.2f,1));
        assertEquals(a,WaterSeam.corner(.9f,.4f,-1,Float.NaN));
    }

    @Test void onlyWetJoinedEdgeMovesAndBottomOfSideStaysPut() {
        for (int step : new int[]{1,4,6}) {
            Sampling grid = new Sampling(128,384,step);
            int i = grid.columns()-1;
            var bytes = ByteBuffer.allocate(4*32);
            for (int v = 0; v < 4; v++) {
                bytes.putFloat(v*32,v == 3 ? i*step/128f : 1);
                bytes.putFloat(v*32+4,(v == 2 ? 1f : 1.6f)*step/128);
                bytes.putFloat(v*32+8,(v == 1 ? 2f : 1f)*step/128);
            }
            long owner = QuadCells.pack(i,1,1) | QuadCells.FLUID | QuadCells.WATER;
            var before = bytes.array().clone();
            for (float other : new float[]{0,-1,Float.NaN}) {
                WaterSeam.join(bytes,0,32,owner,grid,(x,y,z) -> x > i ? other : .9f);
                assertArrayEquals(before,bytes.array());
            }
            WaterSeam.join(bytes,0,32,owner,grid,(x,y,z) -> .9f);
            assertEquals(1.899f*step/128,bytes.getFloat(4),1e-7);
            assertEquals(bytes.getFloat(4),bytes.getFloat(36));
            assertEquals(step/128f,bytes.getFloat(68));
            assertEquals(1.6f*step/128,bytes.getFloat(100));
        }
    }
}
