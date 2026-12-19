package dev.mapframe3d;

import com.google.common.hash.Hashing;
import java.util.UUID;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.ChunkPos;
import net.neoforged.bus.api.Event;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;

/** One source chunk. Empty bytes explicitly mean ungenerated, never a cache miss. */
public record Terrain(Key key, byte[] data) implements CustomPacketPayload {
    public record Key(UUID world, String dimension, int x, int z) {
        public ChunkPos pos() { return new ChunkPos(x, z); }
    }

    public static final class Arrival extends Event {
        public final Terrain frame;
        Arrival(Terrain frame) { this.frame = frame; }
    }

    /** Batched eviction notices release decoded RAM only, leaving disk snapshots reusable. */
    public static final class Release extends Event implements CustomPacketPayload {
        public static final int MAX_KEYS = 4096;
        private static final Type<Release> TYPE = new Type<>(ResourceLocation.fromNamespaceAndPath(MapFrame3D.ID, "release"));
        static final StreamCodec<FriendlyByteBuf, Release> CODEC = StreamCodec.of(
            (buf, value) -> buf.writeUUID(value.world).writeUtf(value.dimension).writeLongArray(value.positions),
            buf -> new Release(buf.readUUID(), buf.readUtf(), buf.readLongArray(null, MAX_KEYS)));
        private final UUID world;
        private final String dimension;
        private final long[] positions;

        Release(UUID world, String dimension, long[] positions) {
            this.world = world;
            this.dimension = dimension;
            this.positions = positions;
        }

        public void forEach(java.util.function.Consumer<Key> remove) {
            for (long packed : positions) {
                ChunkPos pos = new ChunkPos(packed);
                remove.accept(new Key(world, dimension, pos.x, pos.z));
            }
        }

        @Override public Type<Release> type() { return TYPE; }
    }

    public static final int LIMIT = 980_000;
    static final Type<Terrain> TYPE = new Type<>(ResourceLocation.fromNamespaceAndPath(MapFrame3D.ID, "terrain"));
    static final StreamCodec<FriendlyByteBuf, Terrain> CODEC = StreamCodec.of((buf, frame) -> {
        buf.writeUUID(frame.key.world).writeUtf(frame.key.dimension);
        buf.writeInt(frame.key.x).writeInt(frame.key.z);
        buf.writeByteArray(frame.data);
    }, buf -> new Terrain(new Key(buf.readUUID(), buf.readUtf(), buf.readInt(), buf.readInt()), buf.readByteArray(LIMIT)));

    static void register(RegisterPayloadHandlersEvent event) {
        event.registrar("3")
            .playToClient(TYPE, CODEC, (frame, ctx) -> NeoForge.EVENT_BUS.post(new Arrival(frame)))
            .playToClient(Release.TYPE, Release.CODEC, (packet, ctx) -> NeoForge.EVENT_BUS.post(packet));
    }

    @Override public Type<Terrain> type() { return TYPE; }
    public long version() { return Hashing.sha256().hashBytes(data).asLong(); }
    public boolean fog() { return data.length == 0; }
}
