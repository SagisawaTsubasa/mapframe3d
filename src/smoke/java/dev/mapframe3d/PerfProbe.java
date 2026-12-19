package dev.mapframe3d;

import com.mojang.logging.LogUtils;
import dev.mapframe3d.client.RenderMetrics;
import java.io.File;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.GameRules;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.AABB;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RenderFrameEvent;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import org.slf4j.Logger;

/** Multi-board timing probe: the RenderProbe scene replicated on far chunk-aligned map
 *  anchors, N blank-map boards merged at the tile pad. Writes per-frame and timeline CSV
 *  under screenshots/ and finishes with MF3D_PERF_COMPLETE. Development only. */
public final class PerfProbe implements RenderMetrics.Sink {
    private static final Logger LOG = LogUtils.getLogger();
    private static final BlockPos TILE = new BlockPos(7, -40, 8);
    private static final int ANCHOR = 4096; // Far chunk-aligned source anchor shared by all maps.
    private static final int SETTLE_TICKS = 100, WARMUP_TICKS = 200, STATIC_TICKS = 600, WALK_TICKS = 600;
    private static final String[] PHASES = {"build", "settle", "warmup", "static", "remove", "walk", "shot", "dump"};
    private static final int BUILD = 0, SETTLE = 1, WARMUP = 2, STATIC = 3, REMOVE = 4, WALK = 5, SHOT = 6, DUMP = 7;
    private static final int REMOVE_TICKS = 100;
    private static final int ARRIVAL = 1, ACCEPTED = 2, REBUILD_BEGIN = 3, REBUILD_DONE = 4, FIRST_DRAWN = 5, SCENE_DONE = 6;

    public static boolean enabled() { return System.getProperty("mapframe3d.perf") != null; }

    private final int boards;
    private final long start = System.nanoTime();
    private final Queue<Runnable> build = new ArrayDeque<>();
    private final Set<Terrain.Key> received = new HashSet<>();
    // Written from the server thread (SCENE_DONE) and the client render thread; every
    // iteration goes through synchronized (timeline).
    private final List<long[]> timeline = Collections.synchronizedList(new ArrayList<>());
    private final List<Frame> frames = new ArrayList<>();
    private final Set<Long> firstDrawn = new HashSet<>();
    private final Map<String, Long> shotMtimes = new HashMap<>();
    private final Acc acc = new Acc();

    // Latest upload state per live buffer; keys die with their meshes.
    private final Map<Object, long[]> meshes = new WeakHashMap<>();
    private final Map<Object, Object> partMesh = new WeakHashMap<>();
    private final Map<Object, int[]> parts = new WeakHashMap<>();

    private volatile int phase = BUILD;
    private boolean sceneScheduled;
    private boolean removeScheduled;
    private long removeAtMs;
    private volatile boolean sceneDone;
    private int ticks, phaseTicks, walkTicks, savedCount, displays, stableKeys, slowTicks;
    private long serverTickStartNanos;
    private Method shadowProbe;
    private boolean shadowResolved;

    private static final class Acc {
        int quadsMain, drawsMain, quadsShadow, drawsShadow;
        int compiledParts, compiledQuads, compiledIndexBytes;
        int resortCount, resortBytes, blockEntities;
        long resortNanos;
        final Set<Object> drawn = new HashSet<>();

        void clear() {
            quadsMain = drawsMain = quadsShadow = drawsShadow = 0;
            compiledParts = compiledQuads = compiledIndexBytes = 0;
            resortCount = resortBytes = blockEntities = 0;
            resortNanos = 0;
            drawn.clear();
        }
    }

    private record Frame(int phase, float intervalMs, int quadsMain, int drawsMain, int quadsShadow, int drawsShadow,
                         int compiledParts, int compiledQuads, int compiledIndexBytes,
                         int resortCount, int resortBytes, long resortNanos, int blockEntities, int parts) {}

    public PerfProbe() {
        this.boards = Integer.parseInt(System.getProperty("mapframe3d.perf"));
        String env = System.getProperty("mapframe3d.perfEnv");
        File directory = new File("").getAbsoluteFile();
        if (!directory.getName().equals("v3-perf-" + env + "-b" + boards))
            throw new AssertionError("Expected an isolated perf world, got " + directory);
        if (boards != 0 && tileOffsets(boards).isEmpty())
            throw new AssertionError("Unsupported board count: " + boards);
        NeoForge.EVENT_BUS.addListener(this::tick);
        NeoForge.EVENT_BUS.addListener(this::serverTick);
        NeoForge.EVENT_BUS.addListener(this::serverTickStart);
        NeoForge.EVENT_BUS.addListener(this::frame);
        NeoForge.EVENT_BUS.addListener(this::arrive);
        NeoForge.EVENT_BUS.addListener(this::release);
        NeoForge.EVENT_BUS.addListener(this::tile);
        NeoForge.EVENT_BUS.addListener(this::stage);
        if (!"0".equals(System.getProperty("mapframe3d.perfSink"))) RenderMetrics.sink = this;
        else LOG.info("MF3D_PERF sink disabled (mapframe3d.perfSink=0); timing only");
        LOG.info("MF3D_PERF_START boards={} env={}", boards, env);
    }

    static List<int[]> tileOffsets(int boards) {
        return switch (boards) {
            case 1 -> List.of(new int[]{0, 0});
            case 2 -> List.of(new int[]{0, 0}, new int[]{1, 0});
            case 3 -> List.of(new int[]{0, 0}, new int[]{1, 0}, new int[]{0, 1});
            case 4 -> List.of(new int[]{0, 0}, new int[]{1, 0}, new int[]{0, 1}, new int[]{1, 1});
            case 9 -> List.of(new int[]{-1, -1}, new int[]{-1, 0}, new int[]{-1, 1}, new int[]{0, -1},
                new int[]{0, 0}, new int[]{0, 1}, new int[]{1, -1}, new int[]{1, 0}, new int[]{1, 1});
            default -> List.of();
        };
    }

    private void tile(TileEntity.Visible event) { displays++; }

    private void arrive(Terrain.Arrival event) {
        if (event.frame.fog()) return;
        if (received.add(event.frame.key()))
            timeline.add(new long[]{System.nanoTime() - start, ARRIVAL, event.frame.key().pos().toLong()});
    }

    private void release(Terrain.Release event) {
        event.forEach(key -> received.remove(key));
    }

    private boolean stageLogged, hDone;

    private void stage(RenderLevelStageEvent event) {
        if (stageLogged || event.getStage() != net.neoforged.neoforge.client.event.RenderLevelStageEvent.Stage.AFTER_SOLID_BLOCKS)
            return;
        stageLogged = true;
        var shader = com.mojang.blaze3d.systems.RenderSystem.getShader();
        LOG.info("MF3D_H_STAGE stage={} shader={} shadow={}", event.getStage(),
            shader == null ? "null" : shader.getName(), shadowPass());
    }

    /** Scene-local tree columns and strata for classifying forensic vertices. */
    private static String classify(float fx, float fy, float fz) {
        double sx = fx * 128.0, sy = fy * 128.0 - 64.0, sz = fz * 128.0;
        for (int[] c : new int[][]{{-48, -42}, {-48, 32}, {-16, -42}, {-16, 32}}) {
            double ddx = sx - 64 - c[0], ddz = sz - 64 - c[1];
            if (sy > -27.5 && sy < -10.5 && ddx * ddx + ddz * ddz <= 110.0) return "leaves";
            if (sy > -41.5 && sy < -19.5 && ddx * ddx + ddz * ddz <= 0.8) return "log";
        }
        if (sy > -41.3 && sy < -40.8) return "sand";
        return null;
    }

    private int hUploads;
    private float hMinX = Float.MAX_VALUE, hMinY = Float.MAX_VALUE, hMinZ = Float.MAX_VALUE;
    private float hMaxX = -Float.MAX_VALUE, hMaxY = -Float.MAX_VALUE, hMaxZ = -Float.MAX_VALUE;

    @Override public void uploaded(Object mesh, net.minecraft.client.renderer.RenderType layer,
                                   java.nio.ByteBuffer vertices, com.mojang.blaze3d.vertex.VertexFormat format,
                                   int vertexCount) {
        vertices.order(java.nio.ByteOrder.LITTLE_ENDIAN);
        if (hDone) return;
        var entity = format.getElementMapping().get("mc_Entity");
        if (entity == null) {
            hDone = true;
            LOG.info("MF3D_H_FORMAT mc_Entity absent; vertexSize={} mapping={}", format.getVertexSize(),
                format.getElementMapping().keySet());
            return;
        }
        if (hUploads == 0) {
            com.mojang.blaze3d.vertex.VertexFormatElement pos0 = null;
            for (var e : format.getElements())
                if (e.usage() == com.mojang.blaze3d.vertex.VertexFormatElement.Usage.POSITION) pos0 = e;
            int pOff = format.getOffset(pos0), s0 = format.getVertexSize();
            for (int v = 0; v < vertexCount; v++) {
                int b = v * s0 + pOff;
                float x = vertices.getFloat(b), y = vertices.getFloat(b + 4), z = vertices.getFloat(b + 8);
                hMinX = Math.min(hMinX, x); hMaxX = Math.max(hMaxX, x);
                hMinY = Math.min(hMinY, y); hMaxY = Math.max(hMaxY, y);
                hMinZ = Math.min(hMinZ, z); hMaxZ = Math.max(hMaxZ, z);
            }
            LOG.info("MF3D_H_BOUNDS layer={} vertexSize={} count={} mapping={} bounds x[{},{}], y[{},{}], z[{},{}]",
                layer, s0, vertexCount, format.getElementMapping().keySet(),
                hMinX, hMaxX, hMinY, hMaxY, hMinZ, hMaxZ);
            var byName = new StringBuilder();
            for (var entry : format.getElementMapping().entrySet()) {
                var el = entry.getValue();
                byName.append(entry.getKey()).append("(id=").append(el.id()).append(",type=").append(el.type())
                    .append(",usage=").append(el.usage()).append(",count=").append(el.count())
                    .append(",offset=").append(format.getOffset(el)).append(") ");
            }
            var hex = new StringBuilder();
            for (int i = 0; i < Math.min(104, vertices.remaining()); i++)
                hex.append(String.format("%02X", vertices.get(i)));
            LOG.info("MF3D_H_LAYOUT elements: {}", byName);
            LOG.info("MF3D_H_HEX first104: {}", hex);
        }
        hUploads++;
        int entityOffset = format.getOffset(entity), stride = format.getVertexSize();
        com.mojang.blaze3d.vertex.VertexFormatElement position = null;
        for (var e : format.getElements())
            if (e.usage() == com.mojang.blaze3d.vertex.VertexFormatElement.Usage.POSITION) position = e;
        int positionOffset = format.getOffset(position);
        var classes = new java.util.LinkedHashMap<String, java.util.TreeSet<Long>>();
        var samples = new StringBuilder();
        for (int v = 0; v < vertexCount; v += 4) {
            int base = v * stride;
            float x = vertices.getFloat(base + positionOffset);
            float y = vertices.getFloat(base + positionOffset + 4);
            float z = vertices.getFloat(base + positionOffset + 8);
            String cls = classify(x, y, z);
            if (cls == null) continue;
            short e0 = vertices.getShort(base + entityOffset);
            short e1 = vertices.getShort(base + entityOffset + 2);
            classes.computeIfAbsent(cls, k -> new java.util.TreeSet<>()).add(((long) e0 << 16) | (e1 & 0xFFFFL));
            if (samples.length() < 600)
                samples.append(String.format("%s v0=(%.3f,%.3f,%.3f) mc_Entity=(%d,%d); ",
                    cls, x, y, z, (int) e0, (int) e1));
        }
        if (classes.isEmpty()) return;
        LOG.info("MF3D_H_DUMP layer={} stride={} mc_EntityOffset={} positionOffset={} samples={}",
            layer, stride, entityOffset, positionOffset, samples);
        for (var e : classes.entrySet())
            LOG.info("MF3D_H_CLASS {} {} quads>=1 mc_EntityValues={}", layer, e.getKey(), e.getValue());
        if (classes.containsKey("leaves")) hDone = true;
    }

    private void serverTickStart(ServerTickEvent.Pre event) {
        serverTickStartNanos = System.nanoTime();
    }

    // --- Scene construction, one slice per server tick -------------------------------

    private void serverTick(ServerTickEvent.Post event) {
        if (serverTickStartNanos != 0) {
            long ms = (System.nanoTime() - serverTickStartNanos) / 1_000_000;
            if (ms >= 40 && ++slowTicks % 20 == 1)
                LOG.info("MF3D_PERF_SERVERTICK {} ms at {} ms (slowTicks={})", ms,
                    (System.nanoTime() - start) / 1_000_000, slowTicks);
        }
        Runnable task = build.poll();
        if (task != null) {
            task.run();
            return;
        }
        if (phase == WALK) {
            walkTicks++;
            if (walkTicks <= WALK_TICKS) {
                var player = event.getServer().getPlayerList().getPlayers().getFirst();
                double x = 7.5 + 3 * Math.sin(2 * Math.PI * walkTicks / 40.0);
                player.connection.teleport(x, -39.125, 5.5, 0, 38);
            }
        }
    }

    private void scheduleScene(MinecraftServer server) {
        enqueueScene(server, build, boards, () -> finishScene(server));
    }

    /** The shared probe scene: legacy terrain at the pad plus one replica per map anchor,
     *  one server-tick slice per build-queue item. Identical for every probe. */
    static void enqueueScene(MinecraftServer server, Queue<Runnable> build, int boards, Runnable finish) {
        var level = server.overworld();
        build.add(() -> {
            level.getGameRules().getRule(GameRules.RULE_DOMOBSPAWNING).set(false, server);
            level.getGameRules().getRule(GameRules.RULE_RANDOMTICKING).set(0, server);
            level.getGameRules().getRule(GameRules.RULE_DAYLIGHT).set(false, server);
            level.getGameRules().getRule(GameRules.RULE_WEATHER_CYCLE).set(false, server);
            // Far LOD teleports land the player outside the subscription range before the
            // destination chunk reaches the client, so the fall must not kill the probe.
            level.getGameRules().getRule(GameRules.RULE_FALL_DAMAGE).set(false, server);
            level.setDayTime(6000);
            level.setWeatherParameters(100000, 0, false, false);
        });
        build.add(() -> clearTiles(level));
        // The legacy scene around the pad, plus one replica per map anchor.
        List<int[]> centers = new ArrayList<>();
        centers.add(new int[]{0, 0});
        if (boards > 0) {
            int[] first = tileOffsets(boards).get(0);
            for (int[] t : tileOffsets(boards))
                centers.add(new int[]{ANCHOR + (t[0] - first[0]) * 128, ANCHOR + (t[1] - first[1]) * 128});
        }
        for (int[] c : centers)
            for (int z = -64; z < 64; z += 4) {
                int cx = c[0], cz = c[1], z0 = z;
                build.add(() -> {
                    for (int dz = z0; dz < Math.min(z0 + 4, 64); dz++) writeRow(level, cx, cz, dz);
                });
            }
        for (int[] c : centers) {
            int cx = c[0], cz = c[1];
            build.add(() -> {
                for (int x = 18; x < 46; x++) for (int y = -46; y < -26; y++) {
                    level.setBlock(new BlockPos(cx + x, y, cz - 16), Blocks.LIGHT_BLUE_STAINED_GLASS.defaultBlockState(), 2);
                    level.setBlock(new BlockPos(cx + x, y, cz + 12), Blocks.ICE.defaultBlockState(), 2);
                }
            });
            for (int tx = -48; tx <= -16; tx += 32) for (int tz = -42; tz <= 32; tz += 32) {
                int tx0 = tx, tz0 = tz;
                build.add(() -> {
                    for (int y = -41; y < -19; y++)
                        level.setBlock(new BlockPos(cx + tx0, y, cz + tz0), Blocks.OAK_LOG.defaultBlockState(), 2);
                    for (int i = -10; i <= 10; i++) for (int k = -10; k <= 10; k++)
                        for (int j = -8; j <= 8; j++) if (i * i + j * j + k * k <= 100)
                            level.setBlock(new BlockPos(cx + tx0 + i, -19 + j, cz + tz0 + k),
                                Blocks.OAK_LEAVES.defaultBlockState(), 2);
                });
            }
        }
        build.add(() -> {
            for (int x = -3; x <= 3; x++) for (int z = -3; z <= 3; z++)
                level.setBlockAndUpdate(TILE.offset(x, -1, z), Blocks.BIRCH_PLANKS.defaultBlockState());
        });
        if (boards > 0) build.add(() -> placeBoards(server, boards));
        build.add(finish);
    }

    /** Legacy tiles would stay subscribed from earlier runs; remove every saved board tile. */
    static void clearTiles(ServerLevel level) {
        List<BlockPos> stale = new ArrayList<>(Boards.get(level).byPos.keySet());
        for (int dx = -2; dx <= 2; dx++) for (int dz = -2; dz <= 2; dz++)
            stale.add(TILE.offset(dx, 0, dz));
        for (BlockPos pos : stale) {
            level.getChunkAt(pos); // The block entity must be loaded before it can be removed.
            if (level.getBlockEntity(pos) instanceof TileEntity) level.destroyBlock(pos, false);
        }
        // TileBlock.onRemove pops the stored map into the world; drop those item entities.
        for (var item : level.getEntitiesOfClass(net.minecraft.world.entity.item.ItemEntity.class,
            new AABB(TILE).inflate(8))) item.discard();
    }

    private static void writeRow(ServerLevel level, int cx, int cz, int z) {
        for (int x = -64; x < 64; x++) {
            boolean pool = x > 14 && x < 60 && z > -54 && z < 46;
            for (int y = -60; y <= -42; y++) {
                var block = pool && y > -48 ? Blocks.WATER : y == -42 ? Blocks.SAND : Blocks.SANDSTONE;
                if (x >= -58 && x < -8 && z >= -60 && z < -24 && y >= -59 && y < -44)
                    block = y == -59 ? Blocks.GOLD_BLOCK : y < -52 ? Blocks.WATER : Blocks.AIR;
                level.setBlock(new BlockPos(cx + x, y, cz + z), block.defaultBlockState(), 2);
            }
        }
    }

    static void placeBoards(MinecraftServer server, int boards) {
        var level = server.overworld();
        var offsets = tileOffsets(boards);
        int[] first = offsets.get(0);
        BlockPos core = TILE.offset(first[0], 0, first[1]);
        var player = net.neoforged.neoforge.common.util.FakePlayerFactory.getMinecraft(level);
        ItemStack filled = net.minecraft.world.item.MapItem.create(level, ANCHOR, ANCHOR, (byte) 0, true, false);
        ServerSmoke.place(player, core, filled);
        for (int i = 1; i < offsets.size(); i++)
            ServerSmoke.place(player, TILE.offset(offsets.get(i)[0], 0, offsets.get(i)[1]), new ItemStack(Items.MAP));
        var board = Boards.get(level).byPos.get(core);
        if (board == null || board.tiles.size() != boards)
            throw new AssertionError("Board merge failed: " + (board == null ? "none" : board.tiles.size()) + " of " + boards);
        LOG.info("MF3D_PERF_SCENE boards={} mergedTiles={} anchor=({}, {})", boards, board.tiles.size(), ANCHOR, ANCHOR);
    }

    /** Tear off the appended tile: the surviving board must reopen the seam meshes that
     *  were compiled against the removed member's terrain. */
    private void removeBoard(MinecraftServer server) {
        var level = server.overworld();
        int[] second = tileOffsets(boards).get(1);
        level.destroyBlock(TILE.offset(second[0], 0, second[1]), false);
        LOG.info("MF3D_D2_REMOVED tile=({}, {}) at {} ms", second[0], second[1], removeAtMs);
    }

    /** TerrainRenderer.seamRadius replica (package-private there); the probe world runs
     *  the default LOD config (baseSample 1, so the coarsest ladder step is 3), giving
     *  band radius 1. Same formula on purpose, so the expected set tracks the renderer. */
    private static int seamRadius(int coarsestStep) {
        return Math.max(1, Math.ceilDiv(coarsestStep * 2, 16));
    }

    private Map<Long,Integer> beforeRemoval = Map.of(), afterRemoval = Map.of();

    @Override public boolean observeEdges() { return true; }
    @Override public void publishedEdges(Map<Long,Integer> edges) {
        if (removeAtMs == 0) beforeRemoval = Map.copyOf(edges);
        else afterRemoval = Map.copyOf(edges);
    }

    /** The eight seam chunks must actually publish more exposed faces. Recompilation
     * is a regression now that an open edge is part of the cached geometry. */
    private void assertSeamReopened() {
        if (boards < 2 || removeAtMs == 0) return;
        int[] first = tileOffsets(boards).get(0), second = tileOffsets(boards).get(1);
        int cx = ANCHOR + (second[0] - first[0]) * 128, cz = ANCHOR + (second[1] - first[1]) * 128;
        int band = seamRadius(3);
        var seam = new HashSet<Long>();
        for (int x = (ANCHOR - 64) >> 4; x <= (ANCHOR + 64 - 1) >> 4; x++)
            for (int z = (ANCHOR - 64) >> 4; z <= (ANCHOR + 64 - 1) >> 4; z++)
                if (x >= ((cx - 64) >> 4) - band && x <= ((cx + 64 - 1) >> 4) + band
                    && z >= ((cz - 64) >> 4) - band && z <= ((cz + 64 - 1) >> 4) + band)
                    seam.add(ChunkPos.asLong(x, z));
        long rebuilt;
        synchronized (timeline) {
            rebuilt = timeline.stream()
                .filter(e -> e[0] / 1_000_000 >= removeAtMs)
                .filter(e -> e[1] == REBUILD_DONE && seam.contains(e[2]))
                .mapToLong(e -> e[2])
                .distinct()
                .count();
        }
        long opened = seam.stream().filter(key -> afterRemoval.getOrDefault(key,0) >
            beforeRemoval.getOrDefault(key,0)).count();
        if (opened != seam.size() || rebuilt != 0)
            throw new AssertionError("After removal opened " + opened + "/" + seam.size() + ", recompiled " + rebuilt);
        LOG.info("MF3D_D2_SEAM_OPENED {} of {} chunks, recompiles={}", opened, seam.size(), rebuilt);
    }

    private void finishScene(MinecraftServer server) {
        // Add before flagging: a client that observes sceneDone must also see SCENE_DONE.
        timeline.add(new long[]{System.nanoTime() - start, SCENE_DONE, 0});
        sceneDone = true;
        var player = server.getPlayerList().getPlayers().getFirst();
        player.connection.teleport(7.5, -39.125, 5.5, 0, 38);
        LOG.info("MF3D_PERF_SCENE_DONE slicesLeft={} ms={}", build.size(), (System.nanoTime() - start) / 1_000_000);
    }

    // --- Client phase driver ----------------------------------------------------------

    private void tick(ClientTickEvent.Post event) {
        var mc = Minecraft.getInstance();
        if (!mc.isGameLoadFinished()) return;
        if (++ticks > 12000) throw new AssertionError("Perf probe timeout in phase " + PHASES[phase]);
        var server = mc.getSingleplayerServer();
        if (server == null || mc.level == null || mc.player == null || mc.screen != null) return;
        mc.options.hideGui = true;
        if (!sceneScheduled) {
            sceneScheduled = true;
            server.execute(() -> scheduleScene(server));
        }
        if (phase == BUILD) {
            if (ticks > 4000 && !sceneDone) throw new AssertionError("Scene build stalled, ticks " + ticks);
            if (!sceneDone) return;
            if (received.size() != expected()) {
                stableKeys = 0;
                return;
            }
            if (++stableKeys < 10) return;
            LOG.info("MF3D_PERF_KEYS expected={} received={} displays={} slowServerTicks={}",
                expected(), received.size(), displays, slowTicks);
            enter(SETTLE);
        } else if (phase == SETTLE) {
            if (++phaseTicks >= SETTLE_TICKS) enter(WARMUP);
        } else if (phase == WARMUP) {
            if (++phaseTicks >= WARMUP_TICKS) enter(STATIC);
        } else if (phase == STATIC) {
            if (phaseTicks == 100) grab(mc, "px1");
            if (phaseTicks == 200) grab(mc, "px2");
            if (phaseTicks == 500) mc.player.connection.sendCommand("mf3d_export");
            if (++phaseTicks >= STATIC_TICKS) {
                grab(mc, "front");
                enter(REMOVE);
            }
        } else if (phase == REMOVE) {
            if (boards < 2) {
                enter(WALK);
            } else {
                if (!removeScheduled) {
                    removeScheduled = true;
                    removeAtMs = (System.nanoTime() - start) / 1_000_000;
                    server.execute(() -> removeBoard(server));
                }
                if (++phaseTicks >= REMOVE_TICKS) {
                    assertSeamReopened();
                    enter(WALK);
                }
            }
        } else if (phase == WALK) {
            if (++phaseTicks >= WALK_TICKS) {
                grab(mc, "later");
                enter(SHOT);
            }
        } else if (phase == SHOT) {
            if (savedCount >= 4) enter(DUMP);
        } else if (phase == DUMP) {
            dump(mc);
            mc.level.disconnect();
            mc.disconnect();
            mc.stop();
        }
    }

    private int expected() { return boards * 64; }

    private void enter(int next) {
        phase = next;
        phaseTicks = 0;
        LOG.info("MF3D_PERF_PHASE {} at {} ms", PHASES[next], (System.nanoTime() - start) / 1_000_000);
    }

    private void grab(Minecraft mc, String name) {
        File capture = new File(mc.gameDirectory, "screenshots/" + name + ".png");
        shotMtimes.put(name, capture.lastModified());
        Screenshot.grab(mc.gameDirectory, capture.getName(), mc.getMainRenderTarget(), message -> savedCount++);
    }

    // --- Frame sampling ---------------------------------------------------------------

    private long lastFrame;

    private void frame(RenderFrameEvent.Pre event) {
        var mc = Minecraft.getInstance();
        if (mc.level == null) return;
        long now = System.nanoTime();
        if (lastFrame != 0)
            frames.add(new Frame(phase, (now - lastFrame) / 1_000_000.0f, acc.quadsMain, acc.drawsMain,
                acc.quadsShadow, acc.drawsShadow, acc.compiledParts, acc.compiledQuads, acc.compiledIndexBytes,
                acc.resortCount, acc.resortBytes, acc.resortNanos, acc.blockEntities, acc.drawn.size()));
        lastFrame = now;
        acc.clear();
    }

    // --- RenderMetrics.Sink (render thread) -------------------------------------------

    // Keep the in-game export comparable with the independent phase CSV.
    private final RenderMetrics.Sink recorder = RenderMetrics.sink;

    @Override public void compiled(Object mesh, Object part,
                                   net.minecraft.client.renderer.RenderType layer, int vertexCount, int indexBytes) {
        if (recorder != null) recorder.compiled(mesh, part, layer, vertexCount, indexBytes);
        recordLayer(mesh, part, vertexCount, indexBytes);
    }

    @Override public void streamed(Object mesh, Object part,
                                   net.minecraft.client.renderer.RenderType layer, int vertexCount, int indexBytes) {
        if (recorder != null) recorder.streamed(mesh, part, layer, vertexCount, indexBytes);
        recordLayer(mesh, part, vertexCount, indexBytes);
    }

    private void recordLayer(Object mesh, Object part, int vertexCount, int indexBytes) {
        int quads = vertexCount / 4;
        partMesh.put(part, mesh);
        parts.put(part, new int[]{quads, indexBytes});
        meshes.computeIfAbsent(mesh, m -> new long[3]);
        acc.compiledParts++;
        acc.compiledQuads += quads;
        acc.compiledIndexBytes += indexBytes;
    }

    @Override public void drawn(Object part) {
        int[] info = parts.get(part);
        submitted(part, info == null ? 0 : info[0]);
    }

    @Override public void submitted(Object part, int quads) {
        if (recorder != null) recorder.submitted(part, quads);
        if (quads == 0) return;
        acc.drawn.add(part);
        if (shadowPass()) {
            acc.quadsShadow += quads;
            acc.drawsShadow++;
        } else {
            acc.quadsMain += quads;
            acc.drawsMain++;
        }
        Object mesh = partMesh.get(part);
        if (mesh != null) {
            long[] entry = meshes.get(mesh);
            if (entry != null && entry[0] != 0 && firstDrawn.add(entry[0]))
                timeline.add(new long[]{System.nanoTime() - start, FIRST_DRAWN, entry[0]});
        }
    }

    @Override public void resorted(Object order, int quads, int indexBytes, long nanos) {
        if (recorder != null) recorder.resorted(order, quads, indexBytes, nanos);
        acc.resortCount++;
        acc.resortBytes += indexBytes;
        acc.resortNanos += nanos;
    }

    @Override public void blockEntities(int rendered) { acc.blockEntities += rendered; }

    @Override public void rebuildBegin(long chunkKey, int queueDepth) {
        timeline.add(new long[]{System.nanoTime() - start, REBUILD_BEGIN, chunkKey});
    }

    @Override public void rebuildDone(long chunkKey, Object mesh) {
        long[] entry = meshes.get(mesh);
        if (entry != null) entry[0] = chunkKey;
        timeline.add(new long[]{System.nanoTime() - start, REBUILD_DONE, chunkKey});
    }

    @Override public void accepted(long chunkKey, int queueDepth) {
        timeline.add(new long[]{System.nanoTime() - start, ACCEPTED, chunkKey});
    }

    @Override public void displayReset(Object display, String reason) {
        LOG.info("MF3D_PERF_RESET {} at {} ms", reason, (System.nanoTime() - start) / 1_000_000);
    }

    private boolean shadowPass() {
        if (!shadowResolved) {
            shadowResolved = true;
            try {
                shadowProbe = Class.forName("net.irisshaders.iris.shadows.ShadowRenderingState")
                    .getMethod("areShadowsCurrentlyBeingRendered");
            } catch (Throwable e) {
                shadowProbe = null;
                LOG.info("MF3D_PERF no Iris shadow probe; every pass counted as main");
            }
        }
        if (shadowProbe == null) return false;
        try {
            return (Boolean) shadowProbe.invoke(null);
        } catch (Throwable e) {
            return false;
        }
    }

    // --- Output -----------------------------------------------------------------------

    private void dump(Minecraft mc) {
        RenderMetrics.sink = null;
        int unique = parts.values().stream().mapToInt(v -> v[0]).sum();
        long uniqueBytes = parts.values().stream().mapToLong(v -> v[1]).sum();
        var csv = new StringBuilder("phase,intervalMs,quadsMain,drawsMain,quadsShadow,drawsShadow," +
            "compiledParts,compiledQuads,compiledIndexBytes,resortCount,resortBytes,resortNanos,blockEntities,parts\n");
        for (Frame f : frames)
            csv.append(PHASES[f.phase()]).append(',').append(f.intervalMs()).append(',')
                .append(f.quadsMain()).append(',').append(f.drawsMain()).append(',')
                .append(f.quadsShadow()).append(',').append(f.drawsShadow()).append(',')
                .append(f.compiledParts()).append(',').append(f.compiledQuads()).append(',')
                .append(f.compiledIndexBytes()).append(',').append(f.resortCount()).append(',')
                .append(f.resortBytes()).append(',').append(f.resortNanos()).append(',')
                .append(f.blockEntities()).append(',').append(f.parts()).append('\n');
        var lines = new StringBuilder("ms,key,kind\n");
        String[] kinds = {"", "arrival", "accepted", "rebuildBegin", "rebuildDone", "firstDrawn", "sceneDone"};
        synchronized (timeline) {
            for (long[] e : timeline)
                lines.append(e[0] / 1_000_000).append(',').append(e[2]).append(',').append(kinds[(int) e[1]]).append('\n');
        }
        try {
            Files.writeString(new File(mc.gameDirectory, "screenshots/perf-frames.csv").toPath(), csv.toString());
            Files.writeString(new File(mc.gameDirectory, "screenshots/perf-timeline.csv").toPath(), lines.toString(),
                StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new AssertionError("Cannot write perf CSV", e);
        }
        for (var entry : shotMtimes.entrySet()) {
            File capture = new File(mc.gameDirectory, "screenshots/" + entry.getKey() + ".png");
            if (capture.length() == 0 || capture.lastModified() <= entry.getValue())
                throw new AssertionError("Missing or stale screenshot: " + capture);
        }
        var intervals = new HashMap<Integer, List<Float>>();
        var sums = new HashMap<Integer, long[]>();
        for (Frame f : frames) {
            intervals.computeIfAbsent(f.phase(), p -> new ArrayList<>()).add(f.intervalMs());
            long[] s = sums.computeIfAbsent(f.phase(), p -> new long[10]);
            s[0] += f.quadsMain(); s[1] += f.drawsMain(); s[2] += f.quadsShadow(); s[3] += f.drawsShadow();
            s[4] += f.compiledQuads(); s[5] += f.resortCount(); s[6] += f.resortBytes(); s[7] += f.resortNanos();
            s[8] += f.blockEntities(); s[9] += f.compiledIndexBytes();
        }
        for (var entry : intervals.entrySet()) {
            var sorted = new ArrayList<>(entry.getValue());
            Collections.sort(sorted);
            int n = sorted.size();
            long[] s = sums.get(entry.getKey());
            double seconds = sorted.stream().mapToDouble(Float::doubleValue).sum() / 1000.0;
            LOG.info("MF3D_PERF_SUMMARY phase={} frames={} fps={} p50ms={} p95ms={} p99ms={} maxMs={} "
                    + "quadsMain/Frame={} drawsMain/Frame={} quadsShadow/Frame={} resortBytes/Frame={} "
                    + "blockEntities/Frame={} compiledQuads={} compiledIndexBytes={} resortNanos={} "
                    + "uniqueQuads={} uniqueIndexBytes={} renderDistance={}",
                PHASES[entry.getKey()], n, seconds > 0 ? Math.round(n / seconds) : 0,
                n > 0 ? sorted.get(n / 2) : 0, n > 0 ? sorted.get((int) (n * 0.95)) : 0,
                n > 0 ? sorted.get((int) Math.ceil(n * 0.99) - 1) : 0, n > 0 ? sorted.get(n - 1) : 0,
                n == 0 ? 0 : s[0] / n, n == 0 ? 0 : s[1] / n, n == 0 ? 0 : s[2] / n, n == 0 ? 0 : s[6] / n,
                n == 0 ? 0 : s[8] / n, s[4], s[9], s[7], unique, uniqueBytes, mc.options.renderDistance().get());
        }
        LOG.info("MF3D_PERF_COMPLETE boards={} frames={} timeline={} displays={}",
            boards, frames.size(), timeline.size(), displays);
    }
}
