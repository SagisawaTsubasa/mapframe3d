package dev.mapframe3d;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.logging.LogUtils;
import java.io.File;
import java.nio.file.Files;
import java.util.HashSet;
import java.util.Set;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.MapItem;
import net.minecraft.world.level.block.Blocks;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.common.util.FakePlayerFactory;
import org.slf4j.Logger;

/** Disposable copies of the nine-map perf world. Run two separate boards
 * sharing a source or one eight-map board at L1 with the shader pack. */
final class BoardProbe {
    private static final Logger LOG = LogUtils.getLogger();
    private static final BlockPos NEAR = new BlockPos(6,-40,7), FAR = NEAR.east(12);
    private final Set<String> known = new HashSet<>();
    private final boolean eight;
    private int phase, elapsed, nextCheck;
    private boolean requested, capturing, lookingAway;
    private volatile boolean saved;
    private boolean sawPreview;
    private dev.mapframe3d.client.ControlsProbe controls;
    private java.util.concurrent.CompletableFuture<Void> clearing;

    BoardProbe() {
        var directory = new File("").getAbsoluteFile().getName();
        eight = directory.equals("v3-client-eight");
        if (!eight && !directory.equals("v3-client-boards"))
            throw new AssertionError("Board probe requires an isolated world");
        if (Boolean.getBoolean("mapframe3d.controls") && new File("").getAbsoluteFile().toPath()
                .endsWith(java.nio.file.Path.of("isolated", "v3-client-boards"))) {
            // A copied save can still have a board at login. During Iris shader
            // startup the server can finish that entire stream before tick one.
            NeoForge.EVENT_BUS.addListener((net.neoforged.neoforge.event.server.ServerStartedEvent event) ->
                PerfProbe.clearTiles(event.getServer().overworld()));
        }
        NeoForge.EVENT_BUS.addListener(this::tick);
    }

    private void setup(MinecraftServer server) {
        var level = server.overworld();
        PerfProbe.clearTiles(level);
        if (Boolean.getBoolean("mapframe3d.waterProbe")) {
            // A pond crossing the east edge of the first map and a falling
            // sheet of water. Only used in an isolated controls world.
            for (int dx = -45; dx <= 45; dx++) for (int dz = -32; dz <= 32; dz++) {
                var bottom = new BlockPos(4096+64+dx,-40,4096+dz);
                level.setBlock(bottom,Blocks.SAND.defaultBlockState(),2);
                for (int dy = 1; dy <= 6; dy++) level.setBlock(bottom.above(dy),
                    Math.abs(dx) == 45 || Math.abs(dz) == 32
                        ? Blocks.STONE.defaultBlockState() : Blocks.WATER.defaultBlockState(),2);
                if (dx >= 12 && dx < 24 && dz == 8) {
                    level.setBlock(bottom.above(26),Blocks.WATER.defaultBlockState(),2);
                    for (int dy = 7; dy < 26; dy++) level.setBlock(bottom.above(dy),
                        Blocks.WATER.defaultBlockState().setValue(net.minecraft.world.level.block.LiquidBlock.LEVEL,8),2);
                }
            }
        }
        var player = FakePlayerFactory.getMinecraft(level);
        for (var pos : eight ? new BlockPos[]{NEAR} : new BlockPos[]{NEAR, FAR}) {
            for (int x = -1; x <= 3; x++) for (int z = -7; z <= 3; z++) {
                level.setBlockAndUpdate(pos.offset(x,-1,z), Blocks.BIRCH_PLANKS.defaultBlockState());
                for (int y = 0; y < 4; y++) level.setBlockAndUpdate(pos.offset(x,y,z), Blocks.AIR.defaultBlockState());
            }
            ServerSmoke.place(player, pos, MapItem.create(level,4096,4096,(byte)0,true,false));
        }
        // Place the extensions before the first model can finish.
        for (int z = 0; z < 3; z++) for (int x = 0; x < 3; x++) {
            if (x+z == 0 || eight && x+z == 4) continue;
            ServerSmoke.place(player, NEAR.offset(x,0,z), new ItemStack(Items.MAP));
        }
        var boards = Boards.get(level);
        if (eight) {
            if (boards.byPos.size() != 8 || boards.byPos.get(NEAR).tiles.size() != 8)
                throw new AssertionError("Failed to join eight maps");
            server.getPlayerList().getPlayers().getFirst().connection.teleport(
                NEAR.getX()+1.5, NEAR.getY(), NEAR.getZ()-5.5, 0, 12);
            return;
        }
        if (boards.byPos.size() != 10 || boards.byPos.get(NEAR) == boards.byPos.get(FAR)
            || !boards.byPos.get(NEAR).at(NEAR).equals(boards.byPos.get(FAR).at(FAR)))
            throw new AssertionError("Failed to place independent boards with shared source");
        move(server, NEAR, 0);
    }

    private static void verifyDrop(MinecraftServer server) {
        var level = server.overworld();
        var data = Boards.get(level);
        server.getPlayerList().getPlayers().getFirst().setItemInHand(
            net.minecraft.world.InteractionHand.OFF_HAND, ItemStack.EMPTY);
        var board = data.byPos.get(FAR);
        var copy = ((TileEntity)level.getBlockEntity(FAR)).map.copy();
        var id = net.minecraft.core.component.DataComponents.MAP_ID;
        var oldId = copy.get(id);
        if (!oldId.equals(TileBlock.droppedMap(level, copy, board.at(FAR)).get(id)))
            throw new AssertionError("An unmoved map changed IDs");
        if (!data.pan(board, net.minecraft.core.Direction.WEST, area -> true))
            throw new AssertionError("Could not move drop test board");
        var box = new net.minecraft.world.phys.AABB(FAR).inflate(1);
        var items = net.minecraft.world.entity.item.ItemEntity.class;
        var before = level.getEntitiesOfClass(items, box);
        level.destroyBlock(FAR, false);
        var drop = level.getEntitiesOfClass(items, box).stream().filter(item -> !before.contains(item))
            .map(item -> item.getItem()).filter(stack -> stack.is(Items.FILLED_MAP)).findFirst().orElseThrow();
        var saved = MapItem.getSavedData(drop, level);
        if (saved == null || saved.centerX != 3968 || saved.centerZ != 4096 || saved.scale != 0
                || saved.dimension != level.dimension() || oldId.equals(drop.get(id))
                || MapItem.getSavedData(copy,level).centerX != 4096)
            throw new AssertionError("Moved drop changed original or retained old source");
        LOG.info("MF3D_DROP center=3968,4096 original=4096,4096 old={} new={}", oldId, drop.get(id));
        PerfProbe.clearTiles(level);
    }

    private static void move(MinecraftServer server, BlockPos core, int yaw) {
        var player = server.getPlayerList().getPlayers().getFirst();
        player.connection.teleport(core.getX()+0.5, core.getY(), core.getZ()-2.5, yaw, 27);
    }

    private void tick(ClientTickEvent.Post event) {
        var mc = Minecraft.getInstance();
        var server = mc.getSingleplayerServer();
        if (server == null || mc.level == null || mc.player == null || mc.screen != null) return;
        if (++elapsed > 4000) throw new AssertionError("Board probe timeout in phase " + phase);
        mc.options.hideGui = true;
        if (controls != null) {
            if (clearing != null) {
                if (!clearing.isDone()) return;
                clearing.join();
                if (!dev.mapframe3d.client.ControlsProbe.empty("removed")) return;
                mc.level.disconnect();
                mc.disconnect();
                if (!dev.mapframe3d.client.ControlsProbe.empty("logout"))
                    throw new AssertionError("Memory retained after disconnect");
                mc.stop();
            } else if (controls.tick(mc, NEAR, FAR)) {
                clearing = java.util.concurrent.CompletableFuture.runAsync(() -> verifyDrop(server), server);
            }
            return;
        }
        File dir = new File(mc.gameDirectory, "mapframe3d");
        var files = elapsed == 1 || requested
            ? dir.listFiles((d,name) -> name.startsWith("export-") && name.endsWith(".json")) : null;
        if (elapsed == 1) {
            if (files != null) for (var file : files) known.add(file.getName());
            if (Boolean.getBoolean("mapframe3d.controls") && !dev.mapframe3d.client.ControlsProbe.empty("initial"))
                throw new AssertionError("Expected an empty copied world");
            server.execute(() -> setup(server));
            nextCheck = 120;
            return;
        }
        if (capturing) {
            if (!saved) return;
            saved = capturing = false;
            if (eight) {
                LOG.info("MF3D_EIGHT_COMPLETE L1 with shadows");
                mc.level.disconnect();
                mc.disconnect();
                mc.stop();
            } else if (++phase == 1) {
                lookingAway = true;
                server.execute(() -> move(server,NEAR,180));
                nextCheck = elapsed+100;
            } else if (phase == 2) {
                server.execute(() -> move(server,FAR,0));
                nextCheck = elapsed+60;
            } else {
                LOG.info("MF3D_BOARDS_COMPLETE shared-source 9+1, turn and swap");
                if (Boolean.getBoolean("mapframe3d.controls")) {
                    controls = new dev.mapframe3d.client.ControlsProbe(mc,FAR);
                    server.execute(() -> move(server,NEAR,0));
                    return;
                }
                mc.level.disconnect();
                mc.disconnect();
                mc.stop();
            }
            return;
        }
        if (elapsed < nextCheck) return;
        if (lookingAway) {
            lookingAway = false;
            server.execute(() -> move(server,NEAR,0));
            nextCheck = elapsed + 60;
            return;
        }
        if (!requested) {
            mc.player.connection.sendCommand("mf3d_export");
            requested = true;
            return;
        }
        if (files == null) return;
        for (var file : files) {
            if (!known.add(file.getName())) continue;
            requested = false;
            var report = read(file);
            var current = report.getAsJsonObject("current");
            var previews = current.getAsJsonObject("previewChunks");
            if (previews.size() > 0) {
                var mode = MapFrame3D.PREVIEW.get();
                if (mode == TerrainPreview.Mode.LOD3 && !previews.has("3")
                    || mode == TerrainPreview.Mode.LOD4 && !previews.has("4"))
                    throw new AssertionError("Unexpected preview density " + previews);
                if (current.get("readyTiles").getAsInt() == current.get("tiles").getAsInt())
                    throw new AssertionError("Preview survived full publication");
                if (!sawPreview) {
                    sawPreview = true;
                    LOG.info("MF3D_PREVIEW active={}", previews);
                    Screenshot.grab(mc.gameDirectory,"preview.png",mc.getMainRenderTarget(), msg -> {});
                }
            }
            LOG.info("MF3D_BOARDS phase={} ticks={} current={}", phase, elapsed, current);
            if (current.get("readyTiles").getAsInt() != (eight ? 8 : 10)) {
                nextCheck = elapsed + 80;
                return;
            }
            var levels = current.getAsJsonObject("tilesPerLevel");
            if (phase == 0 && (MapFrame3D.PREVIEW.get() == TerrainPreview.Mode.LOD3
                    || MapFrame3D.PREVIEW.get() == TerrainPreview.Mode.LOD4)) {
                int restored = current.get("confirmedChunks").getAsInt();
                if (!sawPreview && restored == 0) throw new AssertionError("Preview channel inactive");
                LOG.info("MF3D_PREVIEW done seen={} confirmed={}", sawPreview, restored);
            }
            if (eight) {
                if (current.get("boards").getAsInt() != 1 || current.get("receivedChunks").getAsInt() != 512
                    || levels.get("1").getAsInt() != 8 || current.get("textureEdge").getAsInt() != 8)
                    throw new AssertionError("Wrong eight-map setup " + current);
                if (phase == 0) {
                    phase++;
                    nextCheck = elapsed + 200;
                    return;
                }
                var recent = report.getAsJsonArray("recentFrames");
                if (recent.size() != 120) throw new AssertionError("Missing samples");
                for (var entry : recent) {
                    var frame = entry.getAsJsonObject();
                    if (frame.get("quadsMain").getAsInt() <= 0 || frame.get("quadsShadow").getAsInt() <= 0
                        || frame.get("vertexUploadBytes").getAsLong() != 0)
                        throw new AssertionError("Expected stable main and shadow passes " + frame);
                }
                capturing = true;
                Screenshot.grab(mc.gameDirectory,"eight.png",mc.getMainRenderTarget(), msg -> saved = true);
                return;
            }
            if (current.get("boards").getAsInt() != 2 || current.get("receivedChunks").getAsInt() != 640
                || current.get("snapshotCacheHits").getAsInt()+current.get("snapshotCacheMisses").getAsInt() != 640
                || levels.get("0").getAsInt() != (phase == 2 ? 1 : 9)
                || levels.get("2").getAsInt() != (phase == 2 ? 9 : 1))
                throw new AssertionError("Wrong independent LOD or incomplete tile " + current);
            if (phase == 1) {
                for (var element : report.getAsJsonArray("recentFrames")) {
                    var frame = element.getAsJsonObject();
                    if (frame.get("snapshotCacheHits").getAsInt() != 0
                        || frame.get("snapshotCacheMisses").getAsInt() != 0
                        || frame.get("vertexUploadBytes").getAsLong() != 0)
                        throw new AssertionError("Turning in place reloaded geometry " + frame);
                }
            }
            capturing = true;
            Screenshot.grab(mc.gameDirectory,"board-"+phase+".png",mc.getMainRenderTarget(), msg -> saved = true);
            return;
        }
    }

    private static JsonObject read(File file) {
        try (var reader = Files.newBufferedReader(file.toPath())) {
            return JsonParser.parseReader(reader).getAsJsonObject();
        } catch (java.io.IOException e) { throw new AssertionError(e); }
    }
}
