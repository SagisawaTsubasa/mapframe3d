package dev.mapframe3d;

import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.neoforged.bus.api.Event;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;

/** Authoritative board membership for one board id. Empty member list means the board is gone. */
public record BoardMembers(UUID board, long version, BlockPos core, int floor, String dimension,
                           int scale, int bottom, int height, long[] tiles, int[] xs, int[] zs)
    implements CustomPacketPayload {
    public static final Type<BoardMembers> TYPE =
        new Type<>(ResourceLocation.fromNamespaceAndPath(MapFrame3D.ID, "board_members"));

    public static final class Members extends Event {
        public final BoardMembers list;
        Members(BoardMembers list) { this.list = list; }
    }

    static final StreamCodec<FriendlyByteBuf, BoardMembers> CODEC = StreamCodec.of(
        (buf, m) -> {
            buf.writeUUID(m.board).writeLong(m.version).writeBlockPos(m.core).writeVarInt(m.floor)
                .writeUtf(m.dimension).writeByte(m.scale).writeVarInt(m.bottom).writeVarInt(m.height)
                .writeVarInt(m.tiles.length);
            for (int i = 0; i < m.tiles.length; i++)
                buf.writeLong(m.tiles[i]).writeInt(m.xs[i]).writeInt(m.zs[i]);
        },
        buf -> {
            UUID board = buf.readUUID();
            long version = buf.readLong();
            BlockPos core = buf.readBlockPos();
            int floor = buf.readVarInt();
            String dimension = buf.readUtf();
            int scale = buf.readByte();
            int bottom = buf.readVarInt();
            int height = buf.readVarInt();
            int count = buf.readVarInt();
            long[] tiles = new long[count];
            int[] xs = new int[count];
            int[] zs = new int[count];
            for (int i = 0; i < count; i++) {
                tiles[i] = buf.readLong();
                xs[i] = buf.readInt();
                zs[i] = buf.readInt();
            }
            return new BoardMembers(board, version, core, floor, dimension, scale, bottom, height, tiles, xs, zs);
        });

    /** Removal notice with no membership payload. */
    public static BoardMembers removed(UUID board) {
        return new BoardMembers(board, -1, BlockPos.ZERO, 0, "", 0, 0, 0, new long[0], new int[0], new int[0]);
    }

    @Override public Type<BoardMembers> type() { return TYPE; }

    static void register(RegisterPayloadHandlersEvent event) {
        event.registrar("3").playToClient(TYPE, CODEC,
            (BoardMembers list, net.neoforged.neoforge.network.handling.IPayloadContext ctx) ->
                NeoForge.EVENT_BUS.post(new Members(list)));
    }
}
