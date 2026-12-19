package dev.mapframe3d;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.bus.api.Event;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;

/** Optional first push. Surface samples contain only height above the dimension
 * bottom and a block state ID. They never substitute for a confirmed snapshot. */
public record TerrainPreview(Terrain.Key key, long version, long ticket, int level, long[] samples)
        implements CustomPacketPayload {
    public enum Mode {
        OFF, AUTO, LOD3, LOD4;

        int level(int viewers) {
            return switch (this) {
                case OFF -> 0;
                case AUTO -> viewers >= 4 ? 4 : viewers >= 2 ? 3 : 0;
                case LOD3 -> 3;
                case LOD4 -> 4;
            };
        }
    }

    public TerrainPreview {
        if (level != 3 && level != 4 || samples.length != (level == 3 ? 4 : 1))
            throw new IllegalArgumentException("Bad terrain preview dimensions");
        for (long sample : samples)
            if ((sample >>> 32) > 4096 || (int)sample < 0)
                throw new IllegalArgumentException("Bad terrain preview sample");
    }

    public int step() { return 1 << level; }

    public static final class Arrival extends Event {
        public final TerrainPreview preview;
        Arrival(TerrainPreview preview) { this.preview = preview; }
    }

    private static void writeKey(FriendlyByteBuf buf, Terrain.Key key) {
        buf.writeUUID(key.world()).writeUtf(key.dimension()).writeInt(key.x()).writeInt(key.z());
    }

    private static Terrain.Key readKey(FriendlyByteBuf buf) {
        return new Terrain.Key(buf.readUUID(), buf.readUtf(), buf.readInt(), buf.readInt());
    }

    static final Type<TerrainPreview> TYPE = new Type<>(ResourceLocation.fromNamespaceAndPath(MapFrame3D.ID, "preview"));
    static final StreamCodec<FriendlyByteBuf, TerrainPreview> CODEC = StreamCodec.of((buf, p) -> {
        writeKey(buf, p.key);
        buf.writeLong(p.version).writeLong(p.ticket).writeByte(p.level).writeLongArray(p.samples);
    }, buf -> new TerrainPreview(readKey(buf), buf.readLong(), buf.readLong(), buf.readUnsignedByte(),
        buf.readLongArray(null, 4)));

    @Override public Type<TerrainPreview> type() { return TYPE; }

    /** Only suppresses the sender's outstanding delivery. Cannot request data. */
    public record Cached(Terrain.Key key, long ticket) implements CustomPacketPayload {
        static final Type<Cached> TYPE = new Type<>(ResourceLocation.fromNamespaceAndPath(MapFrame3D.ID, "cached"));
        static final StreamCodec<FriendlyByteBuf, Cached> CODEC = StreamCodec.of((buf, ack) -> {
            writeKey(buf, ack.key);
            buf.writeLong(ack.ticket);
        }, buf -> new Cached(readKey(buf), buf.readLong()));
        @Override public Type<Cached> type() { return TYPE; }
    }

    static void register(RegisterPayloadHandlersEvent event) {
        event.registrar("3").optional()
            .playToClient(TYPE, CODEC, (p, ctx) -> NeoForge.EVENT_BUS.post(new Arrival(p)))
            .playToServer(Cached.TYPE, Cached.CODEC, (ack, ctx) -> {
                if (ctx.player() instanceof ServerPlayer player)
                    Boards.get(player.serverLevel()).push.cached(player, ack);
            });
    }
}
