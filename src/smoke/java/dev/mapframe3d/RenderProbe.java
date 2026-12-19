package dev.mapframe3d;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.logging.LogUtils;
import java.io.File;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.*;
import net.minecraft.world.level.GameRules;
import net.minecraft.world.level.block.Blocks;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.common.util.FakePlayerFactory;
import org.lwjgl.opengl.GL11;
import org.slf4j.Logger;

/** Reproducible single-player scene in disposable copies of a flat level.dat. */
final class RenderProbe {
    private static final Logger LOG = LogUtils.getLogger();
    private static final BlockPos TILE = new BlockPos(7, -40, 8);
    private static final String[] SHOTS = {"front", "later", "side", "map", "stone", "reload"};
    private final Set<Terrain.Key> received = new HashSet<>();
    private int ticks, frames, shot;
    private boolean started;
    private volatile boolean saved;
    private long previousCapture;
    private CompletableFuture<Void> reload;
    private boolean exportSent;
    private int exportTicks;
    private Set<String> exportBefore;

    RenderProbe() {
        String mode = System.getProperty("mapframe3d.renderProbe");
        File directory = new File("").getAbsoluteFile();
        if (!directory.getName().equals("v3-client-render-" + mode))
            throw new AssertionError("Expected an isolated render world, got " + directory);
        NeoForge.EVENT_BUS.addListener(this::tick);
        NeoForge.EVENT_BUS.addListener(this::stage);
        NeoForge.EVENT_BUS.addListener(this::arrive);
    }

    private void arrive(Terrain.Arrival event) {
        if (!event.frame.fog()) received.add(event.frame.key());
    }

    private static void scene(MinecraftServer server) {
        var level = server.overworld();
        level.getGameRules().getRule(GameRules.RULE_DOMOBSPAWNING).set(false, server);
        level.getGameRules().getRule(GameRules.RULE_RANDOMTICKING).set(0, server);
        level.getGameRules().getRule(GameRules.RULE_DAYLIGHT).set(false, server);
        level.getGameRules().getRule(GameRules.RULE_WEATHER_CYCLE).set(false, server);
        level.setDayTime(6000);
        level.setWeatherParameters(100000, 0, false, false);
        for (int x = -64; x < 64; x++) for (int z = -64; z < 64; z++) {
            boolean pool = x > 14 && x < 60 && z > -54 && z < 46;
            for (int y = -60; y <= -42; y++) {
                var block = pool && y > -48 ? Blocks.WATER : y == -42 ? Blocks.SAND : Blocks.SANDSTONE;
                // A sealed chamber. Neither its water nor its gold floor may show through the sand.
                if (x >= -58 && x < -8 && z >= -60 && z < -24 && y >= -59 && y < -44)
                    block = y == -59 ? Blocks.GOLD_BLOCK : y < -52 ? Blocks.WATER : Blocks.AIR;
                level.setBlock(new BlockPos(x,y,z), block.defaultBlockState(), 2);
            }
        }
        for (int x = 18; x < 46; x++) for (int y = -46; y < -26; y++) {
            level.setBlock(new BlockPos(x,y,-16), Blocks.LIGHT_BLUE_STAINED_GLASS.defaultBlockState(), 2);
            level.setBlock(new BlockPos(x,y,12), Blocks.ICE.defaultBlockState(), 2);
        }
        for (int x = -48; x <= -16; x += 32) for (int z = -42; z <= 32; z += 32) {
            for (int y = -41; y < -19; y++)
                level.setBlock(new BlockPos(x,y,z), Blocks.OAK_LOG.defaultBlockState(), 2);
            for (int i = -10; i <= 10; i++) for (int k = -10; k <= 10; k++)
                for (int j = -8; j <= 8; j++) if (i*i + j*j + k*k <= 100)
                    level.setBlock(new BlockPos(x+i,-19+j,z+k), Blocks.OAK_LEAVES.defaultBlockState(), 2);
        }
        for (int x = -3; x <= 3; x++) for (int z = -3; z <= 3; z++)
            level.setBlockAndUpdate(TILE.offset(x,-1,z), Blocks.BIRCH_PLANKS.defaultBlockState());
        level.setBlockAndUpdate(TILE.offset(1,-1,0), Blocks.WATER.defaultBlockState());
        if (!(level.getBlockEntity(TILE) instanceof TileEntity))
            ServerSmoke.place(FakePlayerFactory.getMinecraft(level), TILE, new ItemStack(Items.MAP));
        LOG.info("MF3D_SCENE seed={} at {}", level.getSeed(), TILE);
        position(server, 0);
    }

    private static void position(MinecraftServer server, int shot) {
        var player = server.getPlayerList().getPlayers().getFirst();
        var tile = (TileEntity) server.overworld().getBlockEntity(TILE);
        var item = switch (shot) {
            case 3 -> tile.map.copy();
            case 4 -> new ItemStack(Items.STONE);
            default -> ItemStack.EMPTY;
        };
        player.setItemInHand(InteractionHand.MAIN_HAND, item);
        if (shot == 2) player.connection.teleport(6.05, -40, 7.4, -53, 37);
        else if (shot == 4) player.connection.teleport(7.5, -40, 6.75, -21, 31);
        else player.connection.teleport(7.5, -40, 6.75, 0, 38);
    }

    /** First export file that appeared after the command was sent. */
    private static void verifyExport(File file) {
        try (var in = java.nio.file.Files.newBufferedReader(file.toPath())) {
            var json = com.google.gson.JsonParser.parseReader(in).getAsJsonObject();
            var scene = json.getAsJsonObject("current");
            int hits = scene.get("snapshotCacheHits").getAsInt();
            int misses = scene.get("snapshotCacheMisses").getAsInt();
            if (scene.get("textureEdge").getAsInt() <= 0 || hits + misses != 64
                    || scene.get("readyTiles").getAsInt() != 1 || scene.get("transparentIndexBytes").getAsLong() <= 0)
                throw new AssertionError("Invalid published scene " + scene);
            boolean drawn = false;
            for (var frame : json.getAsJsonArray("recentFrames"))
                drawn |= frame.getAsJsonObject().get("transparentDrawIndexBytes").getAsLong() > 0;
            if (!drawn) throw new AssertionError("No transparent draw in recorded frames");
            LOG.info("MF3D_EXPORT_CURRENT {}", scene);
        } catch (java.io.IOException e) {
            throw new AssertionError("Unreadable export", e);
        }
    }

    private File producedExport() {
        var dir = new File(Minecraft.getInstance().gameDirectory, "mapframe3d");
        var files = dir.listFiles((d, name) -> name.startsWith("export-") && name.endsWith(".json"));
        if (files == null) return null;
        for (var f : files)
            if (!exportBefore.contains(f.getName()) && f.length() > 0) return f;
        return null;
    }

    private void stage(RenderLevelStageEvent event) {
        if (received.size() != 64) return;
        if (frames == 110 && shot == 0) {
            var shader = RenderSystem.getShader();
            LOG.info("MF3D_STAGE {} shader={} color={} atlas={} light={} depth={} write={} blend={}",
                event.getStage(), shader == null ? "null" : shader.getName(), Arrays.toString(RenderSystem.getShaderColor()),
                RenderSystem.getShaderTexture(0), RenderSystem.getShaderTexture(2), GL11.glIsEnabled(GL11.GL_DEPTH_TEST),
                GL11.glGetBoolean(GL11.GL_DEPTH_WRITEMASK), GL11.glIsEnabled(GL11.GL_BLEND));
        }
        if (event.getStage() == RenderLevelStageEvent.Stage.AFTER_LEVEL) frames++;
    }

    private void tick(ClientTickEvent.Post event) {
        var mc = Minecraft.getInstance();
        if (!mc.isGameLoadFinished()) return;
        if (++ticks > 3000) throw new AssertionError("Incomplete scene: " + received.size() + " chunks, shot " + shot);
        var server = mc.getSingleplayerServer();
        if (server == null || mc.level == null || mc.player == null || mc.screen != null) return;
        if (!started) {
            started = true;
            server.execute(() -> scene(server));
        }
        if (reload != null) {
            if (!reload.isDone() || mc.getOverlay() != null) return;
            reload.join();
            reload = null;
            frames = 0;
            LOG.info("MF3D_RELOADED rebuilding visible meshes");
        }
        if (exportSent) {
            var produced = producedExport();
            if (produced != null) {
                verifyExport(produced);
                LOG.info("MF3D_EXPORT_DONE {} ticks={}", produced, exportTicks);
                LOG.info("MF3D_CAPTURES_COMPLETE {} chunks", received.size());
                mc.level.disconnect();
                mc.disconnect();
                mc.stop();
                return;
            }
            if (++exportTicks > 300) throw new AssertionError("mf3d_export produced no file in " + exportBefore);
            return;
        }
        mc.options.hideGui = shot < 3 || shot == 5;
        File capture = new File(mc.gameDirectory, "screenshots/" + SHOTS[shot] + ".png");
        if (saved) {
            if (capture.length() == 0 || capture.lastModified() <= previousCapture)
                throw new AssertionError("Missing or stale screenshot: " + capture);
            if (++shot == SHOTS.length) {
                // One real command round trip: NeoForge executes client commands before send.
                exportSent = true;
                var dir = new File(mc.gameDirectory, "mapframe3d");
                var files = dir.listFiles();
                exportBefore = new HashSet<>();
                if (files != null) for (var f : files) exportBefore.add(f.getName());
                mc.player.connection.sendCommand("mf3d_export");
                return;
            }
            saved = false;
            frames = 0;
            int next = shot;
            if (next != 1) server.execute(() -> position(server, next));
            if (next == 5) reload = mc.reloadResourcePacks();
            return;
        }
        if (frames < (shot == 0 || shot == 5 ? 180 : shot == 1 ? 120 : 65)) return;
        var player = mc.player;
        if (shot == 3 && !player.getMainHandItem().is(Items.FILLED_MAP)
            || shot == 4 && !player.getMainHandItem().is(Items.STONE)) throw new AssertionError("Incorrect held item");
        LOG.info("MF3D_CAPTURE {} xyz=({}, {}, {}) yaw={} pitch={} held={}", SHOTS[shot],
            player.getX(), player.getY(), player.getZ(), player.getYRot(), player.getXRot(), player.getMainHandItem());
        frames = -100000;
        previousCapture = capture.lastModified();
        Screenshot.grab(mc.gameDirectory, capture.getName(), mc.getMainRenderTarget(), message -> saved = true);
    }
}
