package dev.mapframe3d.client;

import com.google.common.hash.Hashing;
import com.mojang.logging.LogUtils;
import java.io.*;
import java.nio.*;
import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.*;
import java.util.zip.*;
import static dev.mapframe3d.client.BoardGeometry.Layer;

/** Derived page and UVs live together. Only solid/cutout affect this key. The other
 * layers (especially transparent sort state) stay with the current assembly. */
final class SurfaceStore {
    private static final int FORMAT = 0x4d465301;
    private final Path root;

    SurfaceStore(Path root) { this.root = root; }

    SurfaceBake.Batch get(List<Layer> input, Layer solid, int cutout, int scale,
                          FrozenAtlas.Sheet source, SurfaceBake.Layout layout) {
        var hash = Hashing.sha256().newHasher().putInt(4).putBoolean(source.compact()).putInt(LodStore.GENERATION)
            .putInt(layout.tangent()).putInt(layout.midBlock())
            .putInt(scale).putInt(source.width()).putInt(source.height()).putInt(source.edge())
            .putInt(solid.index()).putInt(cutout).putInt(solid.stride()).putInt(layout.mid());
        for (int pixel : source.pixels()) hash.putInt(pixel);
        for (var layer : input) {
            if (layer != solid && layer.index() != cutout) continue;
            hash.putInt(layer.index()).putInt(layer.bytes().length).putBytes(layer.bytes());
        }
        for (int material : solid.materials()) hash.putInt(material);
        Path path = root.resolve(hash.hash() + ".mfl");
        if (Files.isRegularFile(path)) {
            try {
                var cached = load(path, input, solid, cutout, source.edge());
                Files.setLastModifiedTime(path, FileTime.from(Instant.now()));
                return cached;
            } catch (IOException bad) {
                LogUtils.getLogger().debug("Ignoring unusable surface page {}", path, bad);
            }
        }
        var fresh = new SurfaceBake(scale, cutout, source, layout, solid).bake(input);
        if (fresh.page() == null) return fresh;
        Path tmp = path.resolveSibling(path.getFileName() + ".tmp");
        try {
            Files.createDirectories(root);
            try (var stream = new GZIPOutputStream(Files.newOutputStream(tmp));
                 var out = new DataOutputStream(new BufferedOutputStream(stream))) {
                SnapshotVersion.CURRENT.write(out, FORMAT);
                out.writeInt(fresh.saved());
                out.writeInt(fresh.strips());
                var page = fresh.page();
                out.writeInt(page.width());
                out.writeInt(page.height());
                byte[] pixels = new byte[page.pixels().length * 4];
                ByteBuffer.wrap(pixels).asIntBuffer().put(page.pixels());
                out.write(pixels);
                for (int index : new int[]{solid.index(),cutout}) {
                    var layer = fresh.layers().stream().filter(l -> l.index() == index).findFirst();
                    out.writeInt(layer.map(l -> l.bytes().length).orElse(0));
                    if (layer.isPresent()) out.write(layer.get().bytes());
                }
            }
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException failure) {
            LogUtils.getLogger().warn("Cannot persist surface page {}", path, failure);
            try { Files.deleteIfExists(tmp); } catch (IOException ignored) {}
        }
        return fresh;
    }

    private static SurfaceBake.Batch load(Path path, List<Layer> input, Layer solid, int cutout, int edge)
        throws IOException {
        try (var in = new DataInputStream(new BufferedInputStream(new GZIPInputStream(Files.newInputStream(path))))) {
            if (!SnapshotVersion.CURRENT.accepts(in, FORMAT)) throw new IOException("Incompatible surface page");
            int saved = in.readInt(), strips = in.readInt();
            int w = in.readInt(), h = in.readInt();
            if (w < 1 || h < 1 || w > 4096 || h > 4096 || saved <= 0 || strips < 0)
                throw new IOException("Invalid page dimensions or counts");
            byte[] pixels = new byte[w*h*4];
            in.readFully(pixels);
            int[] colors = new int[w*h];
            ByteBuffer.wrap(pixels).asIntBuffer().get(colors);
            var layers = new ArrayList<Layer>();
            long remaining = -(long) saved * 4 * solid.stride();
            for (var layer : input) {
                if (layer == solid || layer.index() == cutout) remaining += layer.bytes().length;
                else layers.add(layer);
            }
            for (int index : new int[]{solid.index(),cutout}) {
                int n = in.readInt();
                if (n < 0 || n > remaining || n % (solid.stride() * 4) != 0)
                    throw new IOException("Invalid surface geometry length");
                remaining -= n;
                if (n == 0) continue;
                byte[] bytes = new byte[n];
                in.readFully(bytes);
                layers.add(new Layer(index,solid.stride(),bytes,null,null));
            }
            if (remaining != 0 || in.read() != -1) throw new IOException("Bad surface payload");
            return new SurfaceBake.Batch(layers,new FrozenAtlas.Sheet(w,h,colors,edge),saved,strips,true);
        }
    }
}
