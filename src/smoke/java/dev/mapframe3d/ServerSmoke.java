package dev.mapframe3d;

import com.mojang.logging.LogUtils;
import java.util.Optional;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.level.Level;
import net.minecraft.world.item.*;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.storage.ChunkSerializer;
import net.minecraft.world.phys.*;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.common.util.*;
import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

@Mod(value = MapFrame3D.ID, dist = Dist.DEDICATED_SERVER)
public final class ServerSmoke {
    public ServerSmoke() {
        if (!WorldProbe.enabled()) NeoForge.EVENT_BUS.addListener(this::tick);
    }

    private static void check(boolean value, String name) {
        if (!value) throw new AssertionError(name);
    }

    private void tick(ServerTickEvent.Post event) {
        if (event.getServer().getTickCount() != 20) return;
        ServerLevel level = event.getServer().overworld();
        BlockPos origin = level.getSharedSpawnPos().atY(level.getMaxBuildHeight() - 10);
        FakePlayer player = FakePlayerFactory.getMinecraft(level);
        player.setPos(origin.getX() + 0.5, origin.getY() + 0.5, origin.getZ() + 0.5);
        Boards data = Boards.get(level);
        for (int x = 0; x < 3; x++) for (int z = 0; z < 3; z++) {
            BlockPos p = origin.offset(x, 0, z);
            check(level.isEmptyBlock(p) && level.isEmptyBlock(p.below()), "smoke space must be clear");
            level.setBlockAndUpdate(p.below(), Blocks.STONE.defaultBlockState());
            place(player, p, new ItemStack(Items.MAP));
            check(player.getMainHandItem().isEmpty(), "blank map consumed");
        }
        Boards.Board board = data.byPos.get(origin);
        check(board != null && board.tiles.size() == 9, "3x3 expansion");
        int covered = 0;
        for (Area area : board.tiles.values()) {
            TerrainPush.coverage(data.world(), area, key -> board.progress.arrived(area, key.x(), key.z()));
            board.progress.update(board.tiles.values());
            int expected = 15 * ++covered / 9;
            for (BlockPos pos : board.tiles.keySet()) {
                var state = level.getBlockState(pos);
                check(state.hasAnalogOutputSignal() && state.getAnalogOutputSignal(level, pos) == expected,
                    "comparator follows board average at " + pos);
            }
        }
        LogUtils.getLogger().info("MF3D_COMPARATOR all nine tiles match through signal 15");
        BlockPos corner = origin.offset(2, 0, 2);
        new Scroll(origin, false).apply(player);
        check(((TileEntity) level.getBlockEntity(corner)).floor() == level.getMinBuildHeight() + MapFrame3D.STEP.get(), "shared scroll");
        new Scroll(origin, true).apply(player);
        check(((TileEntity) level.getBlockEntity(corner)).floor() == level.getMinBuildHeight(), "reset scroll");

        BlockPos middle = origin.offset(1, 0, 1);
        ItemStack activated = ((TileEntity) level.getBlockEntity(middle)).map.copy();
        check(MapItem.getSavedData(activated, level) != null, "map activated");
        level.destroyBlock(middle, true);
        var drops = level.getEntitiesOfClass(ItemEntity.class, new AABB(middle).inflate(0.5),
            item -> ItemStack.isSameItemSameComponents(item.getItem(), activated));
        check(drops.size() == 1, "exactly one original map returned");
        ItemStack returned = drops.getFirst().getItem().copy();
        drops.getFirst().discard();
        place(player, middle, returned);
        check(!data.byPos.containsKey(middle) && !returned.isEmpty(), "filled map refused in hole");
        level.destroyBlock(origin, true);
        check(board.core().equals(origin.south()) && board.tiles.size() == 7, "core succession");
        var chunk = level.getChunkAt(corner);
        var key = new Terrain.Key(data.world(), level.dimension().location().toString(), chunk.getPos().x, chunk.getPos().z);
        check(ChunkCapture.live(level, chunk).data().length > 0, "live terrain");
        check(ChunkCapture.stored(level, key, Optional.of(ChunkSerializer.write(level, chunk))).data().length > 0, "saved terrain");
        for (int x = 0; x < 3; x++) for (int z = 0; z < 3; z++) {
            BlockPos pos = origin.offset(x, 0, z);
            level.removeBlock(pos, false);
            level.removeBlock(pos.below(), false);
        }
        check(board.tiles.isEmpty(), "last tile removal");
        level.setBlockAndUpdate(origin.below(), Blocks.STONE.defaultBlockState());
        place(player, origin, returned);
        var held = MapItem.getSavedData(activated, level);
        var reused = data.byPos.get(origin).at(origin);
        check(held.centerX == reused.x() && held.centerZ == reused.z(), "returned map keeps coordinates");
        level.removeBlock(origin.below(), false);
        check(!data.byPos.containsKey(origin) && level.isEmptyBlock(origin), "lost support drops tile");

        var nether = level.getServer().getLevel(Level.NETHER);
        level.setBlockAndUpdate(origin.below(), Blocks.STONE.defaultBlockState());
        level.setBlockAndUpdate(origin.east().below(), Blocks.STONE.defaultBlockState());
        place(player, origin, MapItem.create(nether, -400, -123, (byte) 2, true, false));
        place(player, origin.east(), new ItemStack(Items.MAP));
        var east = (TileEntity) level.getBlockEntity(origin.east());
        var remote = MapItem.getSavedData(east.map, level);
        check(remote.dimension.equals(Level.NETHER) && remote.scale == 2, "source dimension and zoom");
        check(remote.centerX == data.byPos.get(origin).at(origin).x() + 512, "scale two expansion");
        level.removeBlock(origin.below(), false);
        level.removeBlock(origin.east().below(), false);
        check(data.byPos.isEmpty(), "removed both remote tiles");
        LogUtils.getLogger().info("MF3D_SERVER_READY 3x3 maps, scroll, hole, succession, live/saved terrain, pickup, Nether zoom OK");
        event.getServer().halt(false);
    }

    static void place(FakePlayer player, BlockPos pos, ItemStack stack) {
        player.setItemInHand(InteractionHand.MAIN_HAND, stack);
        var hit = new BlockHitResult(Vec3.atBottomCenterOf(pos), Direction.UP, pos.below(), false);
        NeoForge.EVENT_BUS.post(new PlayerInteractEvent.RightClickBlock(player, InteractionHand.MAIN_HAND, pos.below(), hit));
    }
}
