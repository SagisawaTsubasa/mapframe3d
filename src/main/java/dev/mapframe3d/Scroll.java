package dev.mapframe3d;

import net.minecraft.core.BlockPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;

public record Scroll(BlockPos pos, boolean more) implements CustomPacketPayload {
    static final Type<Scroll> TYPE = new Type<>(ResourceLocation.fromNamespaceAndPath(MapFrame3D.ID, "scroll"));
    static final StreamCodec<FriendlyByteBuf, Scroll> CODEC = StreamCodec.of(
        (buf, value) -> buf.writeBlockPos(value.pos).writeBoolean(value.more),
        buf -> new Scroll(buf.readBlockPos(), buf.readBoolean()));

    @Override public Type<Scroll> type() { return TYPE; }

    static void register(RegisterPayloadHandlersEvent event) {
        event.registrar("3").playToServer(TYPE, CODEC, (payload, ctx) -> {
            if (ctx.player() instanceof ServerPlayer player) payload.apply(player);
        });
    }

    void apply(ServerPlayer player) {
        var level = player.serverLevel();
        if (player.isSpectator() || !player.canInteractWithBlock(pos, 0.5)
                || !level.hasChunkAt(pos) || !level.mayInteract(player, pos)
                || !(level.getBlockEntity(pos) instanceof TileEntity)) return;
        Boards data = Boards.get(level);
        Boards.Board board = data.byPos.get(pos);
        if (board != null && board.scroll(more, MapFrame3D.STEP.get())) {
            data.setDirty();
            data.sync(level, board);
        }
    }
}
