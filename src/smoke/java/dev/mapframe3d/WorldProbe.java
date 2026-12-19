package dev.mapframe3d;

import com.mojang.logging.LogUtils;
import java.nio.file.Path;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.GameRules;
import net.minecraft.world.level.block.Blocks;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.common.util.FakePlayerFactory;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

/** Runs only in the isolated flat smoke worlds. No hooks in the mod artifact. */
@Mod(MapFrame3D.ID)
public final class WorldProbe {
    private final BlockPos origin = new BlockPos(7, 6, 8);
    private int elapsed;

    static boolean enabled() { return System.getProperty("mapframe3d.probe") != null; }
    public WorldProbe() {
        if (!enabled()) return;
        Path gameDir = Path.of("").toAbsolutePath().normalize();
        for (String property : new String[] {"java.io.tmpdir", "jdk.net.unixdomain.tmpdir"}) {
            String value = System.getProperty(property);
            if (value == null || !Path.of(value).toAbsolutePath().normalize().equals(gameDir))
                throw new AssertionError(property + " must point to the smoke directory " + gameDir);
        }
        NeoForge.EVENT_BUS.addListener(this::tick);
    }

    private void tick(ServerTickEvent.Post event) {
        var server = event.getServer();
        var level = server.overworld();
        int required = server.isDedicatedServer() ? 2 : 1;
        if (elapsed == 0 && server.getPlayerCount() < required) {
            if (server.getTickCount() > 4800) throw new AssertionError("Missing smoke viewers");
            return;
        }
        if (++elapsed == 1) {
            level.getGameRules().getRule(GameRules.RULE_DOMOBSPAWNING).set(false, server);
            level.getGameRules().getRule(GameRules.RULE_RANDOMTICKING).set(0, server);
            level.getGameRules().getRule(GameRules.RULE_DAYLIGHT).set(false, server);
            level.setDayTime(6000);
            var player = FakePlayerFactory.getMinecraft(level);
            for (int x = -4; x <= 4; x++) for (int z = -7; z <= 3; z++)
                level.setBlockAndUpdate(origin.offset(x,-1,z), Blocks.BIRCH_PLANKS.defaultBlockState());
            for (int radius = 0; radius <= 4; radius++)
                for (int x = -2; x <= 2; x++) for (int z = -2; z <= 2; z++) {
                    if (Math.abs(x) + Math.abs(z) != radius) continue;
                    BlockPos pos = origin.offset(x,0,z);
                    if (level.isEmptyBlock(pos)) ServerSmoke.place(player, pos, new ItemStack(Items.MAP));
                }
            if (Boards.get(level).byPos.size() != 25) throw new AssertionError("5x5 placement failed");
            // A stepped hill, pool and hollow tower exercise side faces, water, cutouts and block entities.
            for (int x = -24; x <= 24; x++) for (int z = -24; z <= 24; z++) {
                int height = (26 - Math.max(Math.abs(x), Math.abs(z))) / 3 * 4;
                for (int dy = 0; dy < height; dy++) {
                    var block = dy == height - 1 ? Blocks.GRASS_BLOCK : Blocks.STONE;
                    level.setBlock(new BlockPos(x - 26, -60 + dy, z + 6), block.defaultBlockState(), 2);
                }
            }
            for (int x = 20; x < 56; x++) for (int z = -25; z < 32; z++)
                level.setBlock(new BlockPos(x,-61,z), Blocks.WATER.defaultBlockState(), 2);
            level.setBlockAndUpdate(new BlockPos(18,-60,18), Blocks.CHEST.defaultBlockState());
            level.removeBlock(new BlockPos(15,1,22), false);
            for (int x = 5; x <= 15; x++) for (int z = 20; z <= 30; z++)
                for (int y = -60; y <= 0; y++) {
                    if (x != 5 && x != 15 && z != 20 && z != 30 && y != 0) continue;
                    var block = y == 0 ? Blocks.DARK_OAK_PLANKS : y % 8 == 0 ? Blocks.GLASS : Blocks.BRICKS;
                    level.setBlock(new BlockPos(x,y,z), block.defaultBlockState(), 2);
                }
            int order = 0;
            for (var viewer : server.getPlayerList().getPlayers())
                viewer.connection.teleport(7.5 + order++ * 1.1, 6.1, 3.5, 0, 22);
            LogUtils.getLogger().info("MF3D_BOARD_READY 5x5, {} viewers", required);
        }
        if (elapsed == 1000) {
            level.setBlockAndUpdate(new BlockPos(15,1,22), Blocks.GOLD_BLOCK.defaultBlockState());
            LogUtils.getLogger().info("MF3D_CHANGED one source chunk");
        }
        if (server.isDedicatedServer() && elapsed > 1000 && server.getPlayerCount() == 0) server.halt(false);
        if (elapsed > 3200) throw new AssertionError("Viewers failed to finish");
    }
}
