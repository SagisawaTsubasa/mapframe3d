package dev.mapframe3d.client;

import com.google.common.hash.Hashing;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.logging.LogUtils;
import dev.mapframe3d.Area;
import dev.mapframe3d.Terrain;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import org.slf4j.Logger;

/** Disk snapshots of compiled LOD meshes, one file per source chunk and stage step.
 *  Written after every compile, loaded instead of compiling when the content key matches,
 *  so a LOD switch uploads already-built data instead of re-tessellating the world. */
final class LodStore {
    private static final Logger LOG = LogUtils.getLogger();
    static final int FORMAT = 0x4d464c32; // "MFL2"
    private static final int MAX_BODY = 1 << 28;
    private final Path root;
    private final CacheWorkers workers = new CacheWorkers("lods");

    LodStore() { this(Path.of("mapframe3d", "lod", "v1")); }
    LodStore(Path root) { this.root = root; }

    Path file(Terrain.Key key, int step) {
        String dimension = HexFormat.of().formatHex(key.dimension().getBytes(StandardCharsets.UTF_8));
        return root.resolve(key.world().toString()).resolve(dimension)
            .resolve(key.x() + "_" + key.z() + "-" + step + ".mfl");
    }

    /** Mesh-builder code generation; bump by hand when Sampling, TerrainMesh or QuadOrder
     *  start producing different vertices, so meshes from older code stop loading. Kept
     *  separate from FORMAT, which identities the on-disk layout instead. */
    static final int GENERATION = 5;
    /** Resource-reload generation; forget() bumps it on every reload. */
    private static volatile int reloadGen;

    /** Content identity of one compiled chunk mesh: the terrain data it came from, the
     *  stage it was built at, the floor/fog settings, the session's vertex format, the
     *  neighbor context (see Display.contextHash) and both code generations the mesh
     *  really depends on (GENERATION and reloadGen). A changed input changes the key, so
     *  a stale mesh can never be served from disk.
     *  shortcut: fingerprint is the vertex size only; layout identity is guarded by
     *  restore's mode/size validation, escalate when a third same-size format appears. */
    static long contentKey(long version, int step, int floor, boolean fog, int fingerprint,
                           long context, Area area) {
        return contentKey(version, step, floor, fog, fingerprint, context, area, 0);
    }

    static long contentKey(long version, int step, int floor, boolean fog, int fingerprint,
                           long context, Area area, long atlas) {
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(bytes)) {
            out.writeLong(version);
            out.writeInt(step);
            out.writeInt(floor);
            out.writeBoolean(fog);
            out.writeInt(fingerprint);
            out.writeLong(context);
            out.writeLong(atlas);
            out.writeInt(GENERATION);
            out.writeInt(reloadGen);
            out.writeInt(area.width());
            out.writeInt(area.minX());
            out.writeInt(area.minZ());
            out.writeInt(area.bottom());
            out.writeInt(area.height());
        } catch (IOException impossible) {
            throw new UncheckedIOException(impossible);
        }
        return Hashing.sha256().hashBytes(bytes.toByteArray()).asLong();
    }

    /** Both packing and gzip run on the store worker. */
    static byte[] pack(long contentKey, List<TerrainMesh.LayerData> layers) {
        var payload = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(payload)) {
            out.writeInt(layers.size());
            for (var layer : layers) {
                out.writeInt(layer.layerIndex());
                out.writeInt(layer.vertexSize());
                out.writeInt(layer.vertexCount());
                out.writeInt(layer.indexCount());
                out.writeInt(layer.mode().ordinal());
                out.writeInt(layer.indexType().ordinal());
                out.writeInt(layer.vertices().length);
                out.write(layer.vertices());
                for (long owner : layer.owners()) out.writeLong(owner);
            }
        } catch (IOException impossible) {
            throw new UncheckedIOException(impossible);
        }
        byte[] body = payload.toByteArray();
        var image = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(image)) {
            SnapshotVersion.CURRENT.write(out, FORMAT);
            out.writeLong(contentKey);
            out.writeLong(Hashing.sha256().hashBytes(body).asLong());
            out.writeInt(body.length);
            out.write(body);
        } catch (IOException impossible) {
            throw new UncheckedIOException(impossible);
        }
        return image.toByteArray();
    }

    /** Parses the payload body back into layer records; any structural damage throws.
     *  The layer index is only range-checked here; the consumer validates it against the
     *  live layer list so a shifted vanilla layer order can never silently misrender. */
    static List<TerrainMesh.LayerData> unpack(byte[] body) {
        try (var in = new DataInputStream(new ByteArrayInputStream(body))) {
            int count = in.readInt();
            if (count < 0 || count > 16) throw new IOException("Bad LOD layer count " + count);
            var layers = new ArrayList<TerrainMesh.LayerData>(count);
            for (int i = 0; i < count; i++) {
                int index = in.readInt();
                int vertexSize = in.readInt();
                int vertexCount = in.readInt();
                int indexCount = in.readInt();
                int mode = in.readInt();
                int indexType = in.readInt();
                int bytes = in.readInt();
                if (index < 0 || index > 255 || bytes < 0 || bytes > MAX_BODY || vertexSize < 12
                    || vertexCount < 0 || vertexCount % 4 != 0 || indexCount != vertexCount / 4 * 6L
                    || (long) vertexCount * vertexSize != bytes || bytes + vertexCount * 2L > in.available()
                    || mode < 0 || mode >= VertexFormat.Mode.values().length
                    || indexType < 0 || indexType >= VertexFormat.IndexType.values().length)
                    throw new IOException("Bad LOD layer entry " + index);
                var vertices = new byte[bytes];
                in.readFully(vertices);
                var owners = new long[vertexCount / 4];
                for (int q = 0; q < owners.length; q++) owners[q] = in.readLong();
                layers.add(new TerrainMesh.LayerData(index, vertexSize, vertexCount, indexCount,
                    VertexFormat.Mode.values()[mode], VertexFormat.IndexType.values()[indexType], vertices, owners));
            }
            if (in.read() != -1) throw new IOException("Trailing bytes in LOD payload");
            return List.copyOf(layers);
        } catch (IOException ex) {
            throw new UncheckedIOException("Corrupt LOD payload", ex);
        }
    }

    /** Returns the stored layer payload when the file carries the exact content key and
     *  an intact payload, null otherwise. Every attempt is reported to the metrics sink
     *  with its read latency. */
    byte[] load(Terrain.Key key, int step, long contentKey) {
        Path path = file(key, step);
        var metrics = RenderMetrics.sink;
        long start = System.nanoTime();
        if (!Files.isRegularFile(path)) {
            LOG.debug("LOD miss (no file) {} key={}", path.getFileName(), contentKey);
            if (metrics != null) metrics.lodStore(key.pos().toLong(), step, false, false, 0, System.nanoTime() - start);
            return null;
        }
        try (var input = Files.newInputStream(path);
             var stream = new GZIPInputStream(input);
             var in = new DataInputStream(stream)) {
            if (!SnapshotVersion.CURRENT.accepts(in, FORMAT) || in.readLong() != contentKey) {
                LOG.debug("LOD version or key mismatch {} expected={}", path.getFileName(), contentKey);
                if (metrics != null) metrics.lodStore(key.pos().toLong(), step, false, false, 0, System.nanoTime() - start);
                return null;
            }
            long digest = in.readLong();
            int bytes = in.readInt();
            if (bytes < 0 || bytes > MAX_BODY) {
                if (metrics != null) metrics.lodStore(key.pos().toLong(), step, false, false, 0, System.nanoTime() - start);
                return null;
            }
            byte[] body = in.readNBytes(bytes);
            if (body.length != bytes || in.read() != -1) {
                if (metrics != null) metrics.lodStore(key.pos().toLong(), step, false, false, 0, System.nanoTime() - start);
                return null;
            }
            if (Hashing.sha256().hashBytes(body).asLong() != digest) {
                if (metrics != null) metrics.lodStore(key.pos().toLong(), step, false, false, 0, System.nanoTime() - start);
                return null;
            }
            Files.setLastModifiedTime(path, FileTime.from(Instant.now()));
            if (metrics != null)
                metrics.lodStore(key.pos().toLong(), step, true, false, bytes, System.nanoTime() - start);
            return body;
        } catch (IOException ex) {
            LOG.debug("Ignoring unreadable LOD snapshot {}", path, ex);
            if (metrics != null) metrics.lodStore(key.pos().toLong(), step, false, false, 0, System.nanoTime() - start);
            return null;
        }
    }

    // Reads and writes for the same chunk share a FIFO across all LOD stages.
    CompletableFuture<List<TerrainMesh.LayerData>> readAsync(Terrain.Key key, int step, long contentKey) {
        return CompletableFuture.supplyAsync(() -> {
            byte[] body = load(key, step, contentKey);
            if (body == null) return null;
            try {
                return unpack(body);
            } catch (UncheckedIOException corrupt) {
                LOG.warn("Ignoring damaged LOD entry {}", key, corrupt);
                return null;
            }
        }, workers.forChunk(key));
    }

    void saveAsync(Terrain.Key key, int step, long contentKey, List<TerrainMesh.LayerData> layers) {
        workers.forChunk(key).execute(() -> write(key, step, pack(contentKey, layers)));
    }

    void saveAsync(Terrain.Key key, int step, byte[] image) {
        workers.forChunk(key).execute(() -> write(key, step, image));
    }

    private void write(Terrain.Key key, int step, byte[] image) {
            Path path = file(key, step);
            Path part = path.resolveSibling(path.getFileName() + ".tmp");
            try {
                Files.createDirectories(path.getParent());
                try (var raw = Files.newOutputStream(part);
                     var out = new GZIPOutputStream(raw)) {
                    out.write(image);
                }
                // A concurrent load on the render thread can hold the target open for a few
                // milliseconds (antivirus scans can too); retry the replace instead of
                // dropping the snapshot.
                IOException failure = null;
                for (int attempt = 0; attempt < 5; attempt++) {
                    try {
                        if (attempt == 0) {
                            try {
                                Files.move(part, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                            } catch (AtomicMoveNotSupportedException unsupported) {
                                Files.move(part, path, StandardCopyOption.REPLACE_EXISTING);
                            }
                        } else {
                            Files.move(part, path, StandardCopyOption.REPLACE_EXISTING);
                        }
                        failure = null;
                        break;
                    } catch (IOException retryable) {
                        failure = retryable;
                        try {
                            Thread.sleep(25);
                        } catch (InterruptedException wake) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    }
                }
                if (failure != null) throw failure;
                var sink = RenderMetrics.sink;
                if (sink != null) sink.lodStore(key.pos().toLong(), step, false, true, image.length, 0);
            } catch (IOException ex) {
                try {
                    Files.deleteIfExists(part);
                } catch (IOException cleanup) {
                    LOG.debug("Could not remove the leftover LOD part {}", part, cleanup);
                }
                LOG.warn("Cannot persist LOD snapshot {}", path, ex);
            } catch (RuntimeException ex) {
                // An executor would swallow this into a dead thread; make it loud instead.
                try {
                    Files.deleteIfExists(part);
                } catch (IOException cleanup) {
                    LOG.debug("Could not remove the leftover LOD part {}", part, cleanup);
                }
                LOG.warn("Cannot persist LOD snapshot {}", path, ex);
            }
    }

    void scheduleClean(java.util.function.BooleanSupplier enabled) {
        workers.sweep(() -> clean(enabled, Instant.now()));
    }

    void clean(java.util.function.BooleanSupplier enabled, Instant now) {
        if (!enabled.getAsBoolean() || !Files.isDirectory(root)) return;
        Instant cutoff = now.minus(Duration.ofDays(7));
        try {
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                @Override public FileVisitResult visitFileFailed(Path path, IOException failure) throws IOException {
                    // A surface page can be atomically renamed on the assembly worker.
                    if (failure instanceof NoSuchFileException) return FileVisitResult.CONTINUE;
                    throw failure;
                }

                @Override public FileVisitResult visitFile(Path path, java.nio.file.attribute.BasicFileAttributes attrs)
                        throws IOException {
                    if (!enabled.getAsBoolean()) return FileVisitResult.TERMINATE;
                    String name = path.getFileName().toString();
                    if (attrs.isRegularFile() && (name.endsWith(".mfl") || name.endsWith(".tmp"))
                            && attrs.lastModifiedTime().toInstant().isBefore(cutoff)) {
                        try {
                            if (Files.getLastModifiedTime(path).toInstant().isBefore(cutoff)) Files.deleteIfExists(path);
                        } catch (NoSuchFileException published) {
                            // Renamed after enumeration. Keep sweeping the other entries.
                        }
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException ex) {
            LOG.warn("Could not finish cleaning old LOD snapshots", ex);
        }
    }

    // --- Session vertex format ---------------------------------------------------------

    /** Format captured from an actual compile this session; authoritative once set. */
    private static volatile com.mojang.blaze3d.vertex.VertexFormat compiledFormat;
    private static volatile boolean detectedResolved;
    private static volatile com.mojang.blaze3d.vertex.VertexFormat detectedFormat;

    /** The vertex format this session compiles chunk layers with, or null when it cannot
     *  be determined yet (disk loading stays off until a compile pins it down). Iris
     *  extends the vanilla BLOCK format to TERRAIN whenever a shaderpack is active. */
    static com.mojang.blaze3d.vertex.VertexFormat format(net.minecraft.client.renderer.RenderType layer) {
        var compiled = compiledFormat;
        if (compiled != null) return compiled;
        if (!detectedResolved) {
            detectedFormat = detect(layer);
            detectedResolved = true;
        }
        return detectedFormat;
    }

    /** Compiled-format capture from the builder; corrects any wrong early detection. */
    static void note(com.mojang.blaze3d.vertex.VertexFormat format) { compiledFormat = format; }

    /** Resource reload: formats may change (shaderpack swap), re-detect on next use. The
     *  reload generation also advances, so content keys change and meshes baked under the
     *  previous pack are re-compiled instead of loaded. */
    static void forget() {
        compiledFormat = null;
        detectedResolved = false;
        detectedFormat = null;
        reloadGen++;
    }

    private static com.mojang.blaze3d.vertex.VertexFormat detect(net.minecraft.client.renderer.RenderType layer) {
        try {
            Class<?> iris = Class.forName("net.irisshaders.iris.Iris");
            if (!((Boolean) iris.getMethod("isPackInUseQuick").invoke(null))) return vanilla(layer);
            var formats = Class.forName("net.irisshaders.iris.vertices.IrisVertexFormats");
            return (com.mojang.blaze3d.vertex.VertexFormat) formats.getField("TERRAIN").get(null);
        } catch (ClassNotFoundException absent) {
            return vanilla(layer);
        } catch (Throwable broken) {
            LOG.warn("Cannot resolve the chunk vertex format; LOD disk loading stays off until a mesh compiles", broken);
            return null;
        }
    }

    private static VertexFormat vanilla(net.minecraft.client.renderer.RenderType layer) {
        return layer == null ? com.mojang.blaze3d.vertex.DefaultVertexFormat.BLOCK : layer.format();
    }
}
