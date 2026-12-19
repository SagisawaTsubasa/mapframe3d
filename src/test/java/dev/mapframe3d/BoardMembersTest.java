package dev.mapframe3d;

import io.netty.buffer.Unpooled;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.network.FriendlyByteBuf;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class BoardMembersTest {
    private final BoardMembers list = new BoardMembers(UUID.randomUUID(), 4242, new BlockPos(7, -40, 8),
        -64, "minecraft:the_nether", 1, -64, 384,
        new long[]{1, 2, 3}, new int[]{4096, 4224, -500}, new int[]{4096, 4096, 4097});

    private static BoardMembers roundTrip(BoardMembers value) {
        var buf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            BoardMembers.CODEC.encode(buf, value);
            return BoardMembers.CODEC.decode(buf);
        } finally {
            buf.release();
        }
    }

    @Test void codecRoundTripKeepsAllFields() {
        var back = roundTrip(list);
        assertEquals(list.board(), back.board());
        assertEquals(list.version(), back.version());
        assertEquals(list.core(), back.core());
        assertEquals(list.floor(), back.floor());
        assertEquals(list.dimension(), back.dimension());
        assertEquals(list.scale(), back.scale());
        assertEquals(list.bottom(), back.bottom());
        assertEquals(list.height(), back.height());
        assertArrayEquals(list.tiles(), back.tiles());
        assertArrayEquals(list.xs(), back.xs());
        assertArrayEquals(list.zs(), back.zs());
    }

    @Test void removalNoticeRoundTripsEmpty() {
        var back = roundTrip(BoardMembers.removed(list.board()));
        assertEquals(list.board(), back.board());
        assertEquals(0, back.tiles().length);
        assertEquals(-1, back.version());
    }
}
