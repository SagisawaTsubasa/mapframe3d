package dev.mapframe3d;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.core.registries.Registries;
import net.minecraft.world.level.Level;

/** Map coordinates are in the source dimension, independent of the block holding the map. */
public record Area(String dimension, int x, int z, int scale, int bottom, int height) {
    public int width() { return 128 << scale; }
    public int minX() { return x - width() / 2; }
    public int minZ() { return z - width() / 2; }

    /** Chunks covered along each axis: exactly the counts the server streams for this
     *  area. The two axes disagree when the origin's 16-alignment differs per axis. */
    public int chunksX() { return ((minX() + width() - 1) >> 4) - (minX() >> 4) + 1; }
    public int chunksZ() { return ((minZ() + width() - 1) >> 4) - (minZ() >> 4) + 1; }

    public ResourceKey<Level> key() {
        return ResourceKey.create(Registries.DIMENSION, ResourceLocation.parse(dimension));
    }

    Area offset(int dx, int dz) {
        return new Area(dimension, x + dx * width(), z + dz * width(), scale, bottom, height);
    }

    CompoundTag save() {
        var tag = new CompoundTag();
        tag.putString("Dimension", dimension);
        tag.putInt("X", x);
        tag.putInt("Z", z);
        tag.putInt("Scale", scale);
        tag.putInt("Bottom", bottom);
        tag.putInt("Height", height);
        return tag;
    }

    static Area read(CompoundTag tag) {
        return new Area(tag.getString("Dimension"), tag.getInt("X"), tag.getInt("Z"),
            tag.getInt("Scale"), tag.getInt("Bottom"), tag.getInt("Height"));
    }
}
