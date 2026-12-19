package dev.mapframe3d.client;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class MaterialTest {
    @Test void filterIgnoresTransparentRgbAndDoesNotCrossSpriteEdges() {
        FrozenAtlas.Pixel p = (x,y) -> x < 2 ? 0xff0000ff : 0x00ff0000;
        assertEquals(0xff0000ff, FrozenAtlas.reduce(p, 0, 0, 2));
        assertEquals(0, FrozenAtlas.reduce(p, 2, 0, 2));
        assertEquals(0x800000ff, FrozenAtlas.reduce(p, 0, 0, 4));
        assertEquals(0xff808080, FrozenAtlas.reduce((x,y) -> y == 0 ? -1 : 0xff000000, 0, 0, 2));
    }

    @Test void reservedOrAliasedTextureSlotsAreNeverOverridden() {
        for (int unit : new int[]{-1,0,1,2,7,16}) assertFalse(TerrainMaterials.safeSampler(unit, 16, 7));
        assertTrue(TerrainMaterials.safeSampler(3, 16, 7));
    }

    @Test void largeOwnerCoordinatesDoNotOverlapFlags() {
        long cell = QuadCells.pack(2047,4095,2046) | QuadCells.FLUID;
        assertEquals(2047, QuadCells.x(cell));
        assertEquals(2046, QuadCells.z(cell));
        assertEquals(4095, QuadCells.y(cell));
        assertEquals(0, cell & QuadCells.FULL);
    }
}
