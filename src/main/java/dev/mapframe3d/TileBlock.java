package dev.mapframe3d;

import com.mojang.serialization.MapCodec;
import net.minecraft.core.*;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.*;
import net.minecraft.world.level.*;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.PushReaction;
import net.minecraft.world.level.saveddata.maps.MapItemSavedData;
import net.minecraft.world.phys.shapes.*;
import net.neoforged.neoforge.common.util.BlockSnapshot;
import net.neoforged.neoforge.event.EventHooks;
import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent;

public final class TileBlock extends BaseEntityBlock {
    private static final MapCodec<TileBlock> CODEC = simpleCodec(TileBlock::new);
    private static final VoxelShape SHEET = box(0, 0, 0, 16, 1, 16);

    TileBlock(Properties properties) {
        super(properties.strength(0.1F).noOcclusion().noLootTable().pushReaction(PushReaction.BLOCK));
    }

    @Override protected MapCodec<TileBlock> codec() { return CODEC; }
    @Override public TileEntity newBlockEntity(BlockPos pos, BlockState state) { return new TileEntity(pos, state); }
    @Override protected RenderShape getRenderShape(BlockState state) { return RenderShape.MODEL; }
    @Override protected boolean hasAnalogOutputSignal(BlockState state) { return true; }

    @Override protected int getAnalogOutputSignal(BlockState state, Level level, BlockPos pos) {
        if (!(level instanceof ServerLevel server)) return 0;
        var board = Boards.get(server).byPos.get(pos);
        return board == null ? 0 : board.progress.signal();
    }
    @Override protected VoxelShape getShape(BlockState state, BlockGetter world, BlockPos pos, CollisionContext ctx) {
        return SHEET;
    }

    @Override protected boolean canSurvive(BlockState state, LevelReader level, BlockPos pos) {
        return level.getBlockState(pos.below()).isFaceSturdy(level, pos.below(), Direction.UP);
    }

    @Override protected BlockState updateShape(BlockState state, Direction side, BlockState neighbor,
                                                LevelAccessor level, BlockPos pos, BlockPos neighborPos) {
        if (side == Direction.DOWN && !state.canSurvive(level, pos)) return Blocks.AIR.defaultBlockState();
        return super.updateShape(state, side, neighbor, level, pos, neighborPos);
    }

    static void interact(PlayerInteractEvent.RightClickBlock event) {
        Player player = event.getEntity();
        ItemStack hand = event.getItemStack();
        if (player.isSpectator() || event.getFace() != Direction.UP || !(hand.is(Items.MAP) || hand.is(Items.FILLED_MAP))) return;
        event.setCanceled(true);
        event.setCancellationResult(InteractionResult.sidedSuccess(event.getLevel().isClientSide));
        if (event.getLevel() instanceof ServerLevel level && !place(level, event.getPos().above(), player, hand)) {
            player.displayClientMessage(Component.translatable("mapframe3d.denied"), true);
            event.setCancellationResult(InteractionResult.FAIL);
        }
    }

    private static boolean place(ServerLevel level, BlockPos pos, Player player, ItemStack hand) {
        if (!level.isInWorldBounds(pos) || !level.getWorldBorder().isWithinBounds(pos)
            || !level.mayInteract(player, pos) || !player.mayUseItemAt(pos, Direction.UP, hand)
            || !level.isEmptyBlock(pos) || !MapFrame3D.TILE.get().defaultBlockState().canSurvive(level, pos)) return false;
        boolean blank = hand.is(Items.MAP);
        MapItemSavedData saved = blank
            ? MapItemSavedData.createFresh(pos.getX(), pos.getZ(), (byte) 0, true, false, level.dimension())
            : MapItem.getSavedData(hand, level);
        if (saved == null) return false;
        ServerLevel source = level.getServer().getLevel(saved.dimension);
        if (source == null) return false;
        Area standalone = new Area(saved.dimension.location().toString(), saved.centerX, saved.centerZ,
            saved.scale, source.getMinBuildHeight(), source.getHeight());
        Boards data = Boards.get(level);
        Boards.Placement plan = data.plan(pos, blank, standalone);
        if (plan == null) return false;
        Area area = plan.area();
        source = level.getServer().getLevel(area.key());
        if (source == null) return false;

        BlockSnapshot before = BlockSnapshot.create(level.dimension(), level, pos);
        if (!level.setBlockAndUpdate(pos, MapFrame3D.TILE.get().defaultBlockState())) return false;
        if (EventHooks.onBlockPlace(player, before, Direction.UP) || !(level.getBlockEntity(pos) instanceof TileEntity tile)) {
            before.restore();
            return false;
        }
        tile.map = blank ? MapItem.create(source, area.x(), area.z(), (byte) area.scale(), true, false)
                         : hand.copyWithCount(1);
        data.add(pos, plan);
        tile.update(data, plan.board());
        hand.consume(1, player);
        return true;
    }

    @Override protected void onRemove(BlockState state, Level level, BlockPos pos, BlockState next, boolean moving) {
        if (!state.is(next.getBlock()) && level instanceof ServerLevel server) {
            Boards data = Boards.get(server);
            var owner = data.byPos.get(pos);
            var area = owner == null ? null : owner.tiles.get(pos);
            Boards.Board board = data.remove(pos);
            if (level.getBlockEntity(pos) instanceof TileEntity tile && !tile.map.isEmpty())
                popResource(level, pos, droppedMap(server, tile.map, area));
            data.sync(server, board);
        }
        super.onRemove(state, level, pos, next, moving);
    }

    // Copies of a filled map share their saved data. Allocate only on removal,
    // never rewrite the player's other copies or allocate an ID per pan.
    static ItemStack droppedMap(ServerLevel level, ItemStack original, Area area) {
        if (area == null || !original.is(Items.FILLED_MAP)) return original;
        var saved = MapItem.getSavedData(original, level);
        if (saved != null && saved.centerX == area.x() && saved.centerZ == area.z()
                && saved.dimension.equals(area.key()) && saved.scale == area.scale()) return original;
        var source = level.getServer().getLevel(area.key());
        if (source == null) return original;
        var fresh = MapItem.create(source, area.x(), area.z(), (byte)area.scale(), true, false);
        var drop = original.copy();
        drop.set(DataComponents.MAP_ID, fresh.get(DataComponents.MAP_ID));
        return drop;
    }
}
