package dev.mapframe3d.client;

import com.google.common.hash.Hashing;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.stream.Stream;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.world.inventory.InventoryMenu;

/** Cached vertices carry absolute UVs. A reload counter alone repeats across launches. */
final class AtlasLayout {
    record Sprite(String name, float u0, float v0, float u1, float v1) {}

    static CompletableFuture<Long> capture(Minecraft client, Executor worker) {
        var atlas = (TextureAtlas) client.getTextureManager().getTexture(InventoryMenu.BLOCK_ATLAS);
        var sprites = atlas.getTextures();
        var packs = client.getResourceManager().listPacks().map(pack -> pack.packId()).toList();
        // The atlas replaces the map on reload. Only read immutable sprite metadata,
        // never the images, animations or GL state, on this worker.
        return CompletableFuture.supplyAsync(() -> fingerprint(packs, sprites.entrySet().stream().map(e -> {
            var s = e.getValue();
            return new Sprite(e.getKey().toString(), s.getU0(), s.getV0(), s.getU1(), s.getV1());
        })), worker);
    }

    static long fingerprint(List<String> packs, Stream<Sprite> sprites) {
        var hash = Hashing.sha256().newHasher().putInt(packs.size());
        for (String pack : packs) hash.putInt(pack.length()).putUnencodedChars(pack);
        sprites.sorted(Comparator.comparing(Sprite::name)).forEachOrdered(s ->
            hash.putInt(s.name.length()).putUnencodedChars(s.name)
                .putFloat(s.u0).putFloat(s.v0).putFloat(s.u1).putFloat(s.v1));
        return hash.hash().asLong();
    }
}
