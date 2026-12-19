package dev.mapframe3d;

import java.util.UUID;
import net.minecraft.core.*;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.protocol.game.ClientboundBlockEntityDataPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;

public final class TileEntity extends BlockEntity {
    ItemStack map = ItemStack.EMPTY;
    private Area area;
    private UUID world;
    private BlockPos core;
    private int floor;

    public TileEntity(BlockPos pos, BlockState state) {
        super(MapFrame3D.TILE_ENTITY.get(), pos, state);
    }

    public Area area() { return area; }
    public BlockPos core() { return core; }
    public UUID world() { return world; }
    public int floor() { return floor; }

    void update(Boards data, Boards.Board board) {
        area = board.tiles.get(worldPosition);
        world = data.world();
        core = board.core();
        floor = board.floor();
        setChanged();
        level.sendBlockUpdated(worldPosition, getBlockState(), getBlockState(), 2);
    }

    public static final class Visible extends net.neoforged.bus.api.Event {
        public final TileEntity tile;
        Visible(TileEntity tile) { this.tile = tile; }
    }

    @Override public void onLoad() {
        super.onLoad();
        if (level != null && level.isClientSide)
            net.neoforged.neoforge.common.NeoForge.EVENT_BUS.post(new Visible(this));
        if (level instanceof ServerLevel server) {
            Boards data = Boards.get(server);
            Boards.Board board = data.byPos.get(worldPosition);
            if (board != null) update(data, board);
        }
    }

    @Override protected void saveAdditional(CompoundTag tag, HolderLookup.Provider lookup) {
        super.saveAdditional(tag, lookup);
        tag.put("Map", map.saveOptional(lookup));
        tag.merge(getUpdateTag(lookup));
    }

    @Override protected void loadAdditional(CompoundTag tag, HolderLookup.Provider lookup) {
        super.loadAdditional(tag, lookup);
        if (tag.contains("Map")) map = ItemStack.parseOptional(lookup, tag.getCompound("Map"));
        if (tag.hasUUID("World")) {
            area = Area.read(tag);
            world = tag.getUUID("World");
            core = BlockPos.of(tag.getLong("Core"));
            floor = tag.getInt("Floor");
        }
    }

    @Override public CompoundTag getUpdateTag(HolderLookup.Provider lookup) {
        if (area == null) return new CompoundTag();
        CompoundTag tag = area.save();
        tag.putUUID("World", world);
        tag.putLong("Core", core.asLong());
        tag.putInt("Floor", floor);
        return tag;
    }

    @Override public ClientboundBlockEntityDataPacket getUpdatePacket() {
        return ClientboundBlockEntityDataPacket.create(this);
    }
}
