package dev.mapframe3d;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;

/** The client only requests a direction. The server owns facing, scale and membership. */
public record Pan(BlockPos pos, Arrow arrow) implements CustomPacketPayload {
    public enum Arrow { UP, RIGHT, DOWN, LEFT }
    private static final Type<Pan> TYPE = new Type<>(ResourceLocation.fromNamespaceAndPath(MapFrame3D.ID, "pan"));
    static final StreamCodec<FriendlyByteBuf, Pan> CODEC = StreamCodec.of(
        (buf, value) -> buf.writeBlockPos(value.pos).writeEnum(value.arrow),
        buf -> new Pan(buf.readBlockPos(), buf.readEnum(Arrow.class)));

    @Override public Type<Pan> type() { return TYPE; }

    public record Center(BlockPos pos) implements CustomPacketPayload {
        private static final Type<Center> TYPE = new Type<>(ResourceLocation.fromNamespaceAndPath(MapFrame3D.ID, "center"));
        static final StreamCodec<FriendlyByteBuf, Center> CODEC = StreamCodec.of(
            (buf, value) -> buf.writeBlockPos(value.pos), buf -> new Center(buf.readBlockPos()));
        @Override public Type<Center> type() { return TYPE; }
    }

    static void register(RegisterPayloadHandlersEvent event) {
        event.registrar("3").playToServer(Center.TYPE, Center.CODEC, (payload, ctx) -> {
            if (ctx.player() instanceof ServerPlayer player)
                move(player, payload.pos(), true, Boards::center);
        });
        event.registrar("3").playToServer(TYPE, CODEC, (payload, ctx) -> {
            if (ctx.player() instanceof ServerPlayer player) payload.apply(player);
        });
    }

    Direction direction(Direction facing) {
        return switch (arrow) {
            case UP -> facing;
            case RIGHT -> facing.getClockWise();
            case DOWN -> facing.getOpposite();
            case LEFT -> facing.getCounterClockWise();
        };
    }

    // A fixed landmark moves forward on the board when the sampling window
    // moves backwards in the source world. Keep Boards.pan in source space.
    Direction sourceShift(Direction facing) {
        return direction(facing).getOpposite();
    }

    void apply(ServerPlayer player) {
        move(player, pos, false, (data, board, allowed) -> data.pan(board, sourceShift(player.getDirection()), allowed));
    }

    private interface Move {
        boolean apply(Boards data, Boards.Board board, java.util.function.Predicate<Area> allowed);
    }

    private static void move(ServerPlayer player, BlockPos pos, boolean localOnly, Move move) {
        var level = player.serverLevel();
        if (player.isSpectator() || !player.mayBuild() || !player.canInteractWithBlock(pos, 0.5)
            || !level.hasChunkAt(pos) || !(level.getBlockEntity(pos) instanceof TileEntity)) return;
        var data = Boards.get(level);
        var board = data.byPos.get(pos);
        if (board == null || level.getGameTime() < board.nextPan) return;
        for (var member : board.tiles.keySet()) if (!level.mayInteract(player, member)) return;
        var source = level.getServer().getLevel(board.tiles.get(pos).key());
        if (source == null || localOnly && level != source) return;
        if (!move.apply(data, board, area -> {
            int endX = area.minX() + area.width() - 1, endZ = area.minZ() + area.width() - 1;
            var border = source.getWorldBorder();
            return border.isWithinBounds(new BlockPos(area.minX(),0,area.minZ()))
                && border.isWithinBounds(new BlockPos(endX,0,endZ));
        })) return;
        board.nextPan = level.getGameTime() + 4;
        data.sync(level, board);
    }
}
