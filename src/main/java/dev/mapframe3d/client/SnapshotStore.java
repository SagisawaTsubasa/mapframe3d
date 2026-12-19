package dev.mapframe3d.client;

import com.mojang.logging.LogUtils;
import dev.mapframe3d.Terrain;
import java.io.*;
import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.time.*;
import java.util.BitSet;
import java.util.HexFormat;
import java.util.zip.*;
import org.slf4j.Logger;

/** Only accessed by the ordered cache worker. A file is usable only after server confirmation. */
final class SnapshotStore {
    private static final Logger LOG = LogUtils.getLogger();
    private static final int FORMAT = 0x4d460302;
    private final Path root;

    SnapshotStore(Path root) { this.root = root; }

    Path file(Terrain.Key key) {
        String dimension = HexFormat.of().formatHex(key.dimension().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return root.resolve(key.world().toString()).resolve(dimension).resolve(key.x() + "_" + key.z() + ".mf3");
    }

    record Entry(Terrain frame, BitSet outline) {}

    BitSet load(Terrain frame) {
        var entry = read(frame.key(), frame.version(), frame.data());
        return entry == null ? null : entry.outline();
    }

    Entry confirmed(Terrain.Key key, long version) {
        return read(key, version, null);
    }

    private Entry read(Terrain.Key key, long version, byte[] expected) {
        Path path = file(key);
        if (!Files.isRegularFile(path)) return null;
        try (var input = Files.newInputStream(path);
             var stream = new GZIPInputStream(input);
             var in = new DataInputStream(stream)) {
            if (!SnapshotVersion.CURRENT.accepts(in, FORMAT) || in.readLong() != version) return null;
            int size = in.readInt();
            if (size <= 0 || size > Terrain.LIMIT || expected != null && size != expected.length) return null;
            var frame = new Terrain(key, in.readNBytes(size));
            if (frame.data().length != size) return null;
            if (expected == null ? frame.version() != version : !java.util.Arrays.equals(frame.data(), expected))
                return null;
            int bytes = in.readInt();
            if (bytes < 0 || bytes > 131072) return null;
            byte[] mask = in.readNBytes(bytes);
            if (mask.length != bytes || in.read() != -1) return null;
            Files.setLastModifiedTime(path, FileTime.from(Instant.now()));
            return new Entry(frame, BitSet.valueOf(mask));
        } catch (IOException ex) {
            LOG.debug("Ignoring invalid outline {}", path, ex);
            return null;
        }
    }

    void save(Terrain frame, BitSet outline) {
        Path path = file(frame.key());
        Path part = path.resolveSibling(path.getFileName() + ".tmp");
        try {
            Files.createDirectories(path.getParent());
            try (var raw = Files.newOutputStream(part);
                 var out = new DataOutputStream(new GZIPOutputStream(raw))) {
                SnapshotVersion.CURRENT.write(out, FORMAT);
                out.writeLong(frame.version());
                out.writeInt(frame.data().length);
                out.write(frame.data());
                byte[] mask = outline.toByteArray();
                out.writeInt(mask.length);
                out.write(mask);
            }
            try {
                Files.move(part, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(part, path, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException ex) {
            LOG.warn("Cannot persist map outline {}", path, ex);
        }
    }

    void clean(java.util.function.BooleanSupplier enabled, Instant now) {
        if (!enabled.getAsBoolean() || !Files.isDirectory(root)) return;
        Instant cutoff = now.minus(Duration.ofDays(7));
        try (var files = Files.walk(root)) {
            for (Path path : files.filter(p -> p.getFileName().toString().endsWith(".mf3")).toList()) {
                if (!enabled.getAsBoolean()) return;
                if (Files.getLastModifiedTime(path).toInstant().isBefore(cutoff)) Files.deleteIfExists(path);
            }
        } catch (IOException ex) {
            LOG.warn("Could not finish cleaning old map outlines", ex);
        }
    }
}
