package dev.mapframe3d;

import com.mojang.logging.LogUtils;
import dev.mapframe3d.client.RenderMetrics;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import org.slf4j.Logger;

/** LOD switch probe: the perf scene built once, then 0→1→2→1→0 round trips driven by
 *  server-side teleports along the view axis. Every leg must be pure disk loads — no
 *  mesh rebuild, no face bake, no miss — with exact hit counts; per-leg read latency is
 *  logged and dumped with the store's disk footprint. Cross-thread fields are all
 *  volatile (same as PerfProbe). Development only. */
public final class LodProbe implements RenderMetrics.Sink {
    private static final Logger LOG = LogUtils.getLogger();
    private static final int BUILD_QUIET_TICKS = 50, SETTLE_QUIET_TICKS = 100, LEG_QUIET_TICKS = 30;
    private static final int LEG_CAP_TICKS = 400, TICK_LIMIT = 60000;
    /** North end of the air shaft the far legs stand in (covers view distances up to 13;
     *  teleport fails loudly rather than dropping the player outside the cleared shaft). */
    private static final int SHAFT_END = 260;
    // Legs 0→1→2→1→0 at fractions of the configured LOD2 distance, with disk loads
    // per chunk: a regression restarts at the coarsest stage, so near→mid walks both the
    // L2 and the L1 snapshot before settling on L1.
    private static final double[] LEG_DISTANCE = {0.7, 1.2, 0.7, 0.3};
    private static final int[] LEG_HITS = {2, 1, 1, 1};
    private static final String[] LEG_NAME = {"0->1", "1->2", "2->1", "1->0"};
    private static final String[] PHASES = {"build", "settle", "trip", "dump"};
    private static final int BUILD = 0, SETTLE = 1, TRIP = 2, DUMP = 3;

    public static boolean enabled() { return System.getProperty("mapframe3d.lod") != null; }

    private final int boards;
    private final int rounds;
    private final long start = System.nanoTime();
    private final Queue<Runnable> build = new ArrayDeque<>();
    private final Set<Terrain.Key> received = new HashSet<>();
    private final List<String> rows = new ArrayList<>();
    private final List<Long> readNanos = new ArrayList<>();
    private final Map<String, Long> shotMtimes = new HashMap<>();

    private int phase = BUILD;
    private int ticks, quiet, events, legTicks;
    private int legIndex, hits, misses, rebuilt, baked, saved;
    private long readBytes;
    private boolean sceneScheduled, grabbedFar;
    // sceneDone is written by the server thread and read from the client tick, teleported
    // is toggled from both sides; without volatile a leg could pass quiet early or hang.
    private volatile boolean sceneDone, teleported;

    public LodProbe() {
        this.boards = Integer.parseInt(System.getProperty("mapframe3d.lod"));
        this.rounds = Integer.parseInt(System.getProperty("mapframe3d.lodRounds", "20"));
        File directory = new File("").getAbsoluteFile();
        if (!directory.getName().equals("v3-lod-b" + boards))
            throw new AssertionError("Expected an isolated LOD world, got " + directory);
        if (PerfProbe.tileOffsets(boards).isEmpty())
            throw new AssertionError("Unsupported board count: " + boards);
        NeoForge.EVENT_BUS.addListener(this::tick);
        NeoForge.EVENT_BUS.addListener(this::serverTick);
        NeoForge.EVENT_BUS.addListener(this::arrive);
        NeoForge.EVENT_BUS.addListener(this::release);
        RenderMetrics.sink = this;
        LOG.info("MF3D_LOD_START boards={} rounds={}", boards, rounds);
    }

    private void arrive(Terrain.Arrival event) {
        if (!event.frame.fog()) received.add(event.frame.key());
    }

    private void release(Terrain.Release event) {
        int[] batch = {0};
        event.forEach(key -> {
            removed.add(key);
            batch[0]++;
        });
        LOG.info("MF3D_LOD_RELEASE batch={} removedTotal={}", batch[0], removed.size());
        if (removed.size() > 0 && removed.size() % 64 == 0) {
            var sample = removed.stream().limit(3).map(k -> k.x() + "," + k.z()).toList();
            LOG.info("MF3D_LOD_RELEASE sample keys: {}", sample);
        }
    }

    private final Set<Terrain.Key> removed = new HashSet<>();

    private void serverTick(ServerTickEvent.Post event) {
        Runnable task = build.poll();
        if (task != null) task.run();
    }

    private void tick(ClientTickEvent.Post event) {
        var mc = Minecraft.getInstance();
        if (!mc.isGameLoadFinished()) return;
        if (++ticks > TICK_LIMIT) throw new AssertionError("Lod probe timeout in phase " + PHASES[phase]);
        var server = mc.getSingleplayerServer();
        if (server == null || mc.level == null || mc.player == null || mc.screen != null) return;
        mc.options.hideGui = true;
        if (!sceneScheduled) {
            sceneScheduled = true;
            server.execute(() -> PerfProbe.enqueueScene(server, build, boards, () -> {
                sceneDone = true;
                // A one-block air shaft north of the pad keeps far teleports out of solid
                // vanilla stone; inside the legacy scene rows (z -64..64) the ground tops
                // out at y -42 so those positions stand in open air already. Far teleports
                // drop the player onto the vanilla ground (fall damage is off), since the
                // destination chunk cannot arrive before the client physics run. The map
                // tile and its plank pad (y -41/-40 at x 4..10) stay untouched.
                for (int z = -SHAFT_END; z < -64; z++)
                    for (int y = -39; y <= -30; y++)
                        server.overworld().setBlock(new BlockPos(7, y, z),
                            net.minecraft.world.level.block.Blocks.AIR.defaultBlockState(), 2);
                var player = server.getPlayerList().getPlayers().getFirst();
                player.connection.teleport(7.5, -39.125, 5.5, 0, 38);
                LOG.info("MF3D_LOD_SCENE_DONE slicesLeft={} ms={}", build.size(), elapsed());
            }));
        }
        // Sink events land on this thread between ticks; a leg only counts as quiet once
        // its teleport has actually landed, so the gap before the switch never passes.
        if (events == 0 && (phase != TRIP || teleported)) quiet++;
        else quiet = 0;
        events = 0;
        if (phase == BUILD) {
            if (ticks % 100 == 0)
                LOG.info("MF3D_LOD_BUILD received={} quiet={} ms={}", received.size(), quiet, elapsed());
            if (!sceneDone || received.size() != boards * 64 || quiet < BUILD_QUIET_TICKS) return;
            LOG.info("MF3D_LOD_KEYS received={} ms={}", received.size(), elapsed());
            phase(SETTLE);
        } else if (phase == SETTLE) {
            if (ticks % 100 == 0)
                LOG.info("MF3D_LOD_SETTLE quiet={} hits={} saved={} ms={}", quiet, hits, saved, elapsed());
            if (quiet < SETTLE_QUIET_TICKS) return;
            grab(mc, "lod-front");
            LOG.info("MF3D_LOD_SETTLED saves={} ms={}", saved, elapsed());
            resetLeg();
            phase(TRIP);
            teleport(mc, server);
        } else if (phase == TRIP) {
            if (++legTicks > LEG_CAP_TICKS)
                throw new AssertionError("Leg " + legIndex + " never went quiet: hits=" + hits
                    + " misses=" + misses + " rebuilt=" + rebuilt);
            if (quiet >= LEG_QUIET_TICKS) finishLeg(mc, server);
        } else if (phase == DUMP) {
            dump(mc);
        }
    }

    private void teleport(Minecraft mc, MinecraftServer server) {
        int render = MapFrame3D.DISTANCE.get();
        // North of the core, facing south: yaw 0 looks at the tile dead ahead. South of it
        // the tile would sit behind the camera and the frustum would cull the display.
        double z = 8.5 - LEG_DISTANCE[legIndex % LEG_DISTANCE.length] * render;
        if (z < -SHAFT_END)
            throw new AssertionError("leg z " + z + " falls outside the cleared shaft (ends " + -SHAFT_END
                + "); lower lod.distance2 or raise SHAFT_END");
        // Look just far enough down to center the tile: a steep fixed pitch pushes the tiny
        // distant tile outside the 35-degree vertical half field of view and the frustum
        // culls the whole display, so the switch never happens.
        float pitch = (float) Math.max(1.0, Math.toDegrees(Math.atan2(2.0, Math.abs(z - 8.5))));
        teleported = false;
        server.execute(() -> {
            var player = server.getPlayerList().getPlayers().getFirst();
            player.connection.teleport(7.5, -39.125, z, 0, pitch);
            teleported = true;
            LOG.info("MF3D_LOD_TELEPORT leg={} z={} pitch={} ms={}", legIndex, z, pitch, elapsed());
        });
    }

    private void finishLeg(Minecraft mc, MinecraftServer server) {
        String name = LEG_NAME[legIndex % LEG_NAME.length];
        int expected = boards * 64 * LEG_HITS[legIndex % LEG_HITS.length];
        if (rebuilt != 0) throw new AssertionError("Leg " + name + ": " + rebuilt + " mesh rebuilds, expected 0");
        if (baked != 0) throw new AssertionError("Leg " + name + ": " + baked + " face bakes, expected 0");
        if (misses != 0) throw new AssertionError("Leg " + name + ": " + misses + " disk misses, expected 0");
        if (hits != expected)
            throw new AssertionError("Leg " + name + ": " + hits + " disk hits, expected " + expected);
        rows.add(name + "," + hits + ",0,0,0," + readBytes + "," + p(0.5) + "," + p(0.95) + "," + p(1.0));
        LOG.info("MF3D_LOD_LEG {} loads={} bytes={} p50ms={} p95ms={} maxMs={} ms={}",
            name, hits, readBytes, p(0.5), p(0.95), p(1.0), elapsed());
        if (legIndex % LEG_NAME.length == 1 && !grabbedFar) {
            grabbedFar = true;
            grab(mc, "lod-far");
        }
        legIndex++;
        if (legIndex >= rounds * LEG_NAME.length) {
            phase(DUMP);
            return;
        }
        resetLeg();
        teleport(mc, server);
    }

    private void resetLeg() {
        hits = misses = rebuilt = baked = saved = 0;
        readBytes = 0;
        readNanos.clear();
        quiet = 0;
        legTicks = 0;
    }

    private double p(double quantile) {
        if (readNanos.isEmpty()) return 0;
        var sorted = new ArrayList<>(readNanos);
        Collections.sort(sorted);
        int index = (int) Math.min(sorted.size() - 1, Math.ceil(quantile * sorted.size()) - 1);
        return sorted.get(index) / 1_000_000.0;
    }

    private void grab(Minecraft mc, String name) {
        File capture = new File(mc.gameDirectory, "screenshots/" + name + ".png");
        shotMtimes.put(name, capture.lastModified());
        Screenshot.grab(mc.gameDirectory, capture.getName(), mc.getMainRenderTarget(), message -> {});
    }

    private void dump(Minecraft mc) {
        RenderMetrics.sink = null;
        var csv = new StringBuilder("leg,loads,misses,rebuilds,bakes,bytes,p50ms,p95ms,maxMs\n");
        for (String row : rows) csv.append(row).append('\n');
        long diskFiles = 0, diskBytes = 0;
        var lodRoot = mc.gameDirectory.toPath().resolve("mapframe3d").resolve("lod").resolve("v1");
        if (Files.isDirectory(lodRoot)) {
            try (var stream = Files.walk(lodRoot)) {
                for (var file : stream.filter(Files::isRegularFile).toList()) {
                    if (file.startsWith(lodRoot.resolve("surfaces"))) continue;
                    diskFiles++;
                    diskBytes += Files.size(file);
                }
            } catch (Exception e) {
                throw new AssertionError("Cannot walk the LOD store", e);
            }
        }
        // Three stages per chunk on the default ladder {3,2,1} — the same default-config
        // assumption LEG_HITS makes; revisit if the probe ever runs a non-default config.
        if (diskFiles < boards * 64 * 3)
            throw new AssertionError("LOD store holds " + diskFiles + " files, expected at least "
                + boards * 64 * 3 + " (one file per stage and chunk)");
        try {
            Files.writeString(new File(mc.gameDirectory, "screenshots/perf-lod.csv").toPath(), csv.toString(),
                StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new AssertionError("Cannot write the LOD CSV", e);
        }
        LOG.info("MF3D_LOD_DISK files={} bytes={} root={}", diskFiles, diskBytes, lodRoot);
        for (var entry : shotMtimes.entrySet()) {
            File capture = new File(mc.gameDirectory, "screenshots/" + entry.getKey() + ".png");
            if (capture.length() == 0 || capture.lastModified() <= entry.getValue())
                throw new AssertionError("Missing or stale screenshot: " + capture);
        }
        LOG.info("MF3D_LOD_COMPLETE boards={} rounds={} legs={} ms={}", boards, rounds, rows.size(), elapsed());
        mc.level.disconnect();
        mc.disconnect();
        mc.stop();
    }

    private void phase(int next) {
        phase = next;
        LOG.info("MF3D_LOD_PHASE {} at {} ms", PHASES[next], elapsed());
    }

    private long elapsed() { return (System.nanoTime() - start) / 1_000_000; }

    // --- RenderMetrics.Sink (render thread) -------------------------------------------

    // Only pipeline work counts toward the quiet detector: drawn/resorted/blockEntities
    // fire every frame while meshes are on screen and would pin quiet at zero forever.

    @Override public void compiled(Object mesh, Object part,
                                   net.minecraft.client.renderer.RenderType layer, int vertexCount, int indexBytes) {
        events++;
    }

    @Override public void drawn(Object part) {}

    @Override public void surfaces(int savedQuads, int strips, boolean disk) {
        if (!disk) baked++;
        events++;
        LOG.info("MF3D_LOD_SURFACES saved={} strips={} disk={}", savedQuads, strips, disk);
    }

    @Override public void resorted(Object order, int quads, int indexBytes, long nanos) {}

    @Override public void blockEntities(int rendered) {}

    @Override public void rebuildBegin(long chunkKey, int queueDepth) {
        events++;
        rebuilt++;
    }

    @Override public void rebuildDone(long chunkKey, Object mesh) { events++; }

    @Override public void accepted(long chunkKey, int queueDepth) { events++; }

    @Override public void displayReset(Object display, String reason) { events++; }

    @Override public void uploaded(Object mesh, net.minecraft.client.renderer.RenderType layer,
                                   java.nio.ByteBuffer vertices, com.mojang.blaze3d.vertex.VertexFormat format,
                                   int vertexCount) {
        events++;
        baked++;
    }

    @Override public void lodStore(long chunkKey, int step, boolean hit, boolean save, int bytes, long nanos) {
        var client = net.minecraft.client.Minecraft.getInstance();
        if (!client.isSameThread()) {
            client.execute(() -> lodStore(chunkKey, step, hit, save, bytes, nanos));
            return;
        }
        events++;
        if (save) {
            saved++;
        } else if (hit) {
            hits++;
            readBytes += bytes;
            readNanos.add(nanos);
        } else {
            misses++;
        }
    }
}
