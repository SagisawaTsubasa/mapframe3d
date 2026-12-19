package dev.mapframe3d.client;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class WaterMaterialTest {
    @Test void irisDirectoryAndArchiveMustStillMatchExactPackVersions() {
        String directory = "ComplementaryUnbound_r5.10 + EuphoriaPatches_1.11.2";
        assertTrue(WaterMaterial.supported(directory,32000));
        assertTrue(WaterMaterial.supported(directory + ".zip",32000));
        assertFalse(WaterMaterial.supported(directory,32001));
        assertFalse(WaterMaterial.supported(directory + ".backup",32000));
        assertFalse(WaterMaterial.supported(directory.replace("1.11.2", "1.11.20"),32000));
        assertFalse(WaterMaterial.supported("my-" + directory,32000));
    }

    @Test void requiresKnownPackAndWaterMapping() {
        String pack = "shaderpack-ComplementaryUnbound_r5.10+EuphoriaPatches_1.11.2.zip";
        assertTrue(WaterMaterial.supported(pack,32000));
        assertFalse(WaterMaterial.supported(pack,1));
        assertFalse(WaterMaterial.supported("other.zip",32000));
        assertFalse(WaterMaterial.supported(null,32000));
    }

    @Test void waterTopsReverseFacesAndWaterfallsGetStillWaterWithoutMovingVertices() {
        long water = QuadCells.FLUID | QuadCells.WATER;
        for (int winding : new int[]{1, -1, 0}) {
            var data = ByteBuffer.allocate(52*4).order(ByteOrder.nativeOrder());
            for (int i = 0; i < 4; i++) {
                data.putFloat(i*52,i >= 2 ? winding : 0);
                data.putFloat(i*52+4,1F-i*0.1F);
                data.putFloat(i*52+8,i == 1 || i == 2 ? 1 : 0);
            }
            var before = data.array().clone();
            WaterMaterial.apply(data,0,52,-1,water);
            WaterMaterial.apply(data,0,52,32,QuadCells.FOG);
            WaterMaterial.apply(data,0,52,32,QuadCells.FLUID);
            WaterMaterial.apply(data,0,52,32,QuadCells.FULL | QuadCells.WATER);
            assertArrayEquals(before,data.array());
            assertTrue(WaterMaterial.apply(data,0,52,32,water));
            for (int v = 0; v < 4; v++) {
                assertEquals(32001,data.getShort(v*52+32));
                assertEquals(1,data.getShort(v*52+34));
                data.putInt(v*52+32,0);
            }
            assertArrayEquals(before,data.array());
        }
    }
}
