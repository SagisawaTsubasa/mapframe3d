package dev.mapframe3d;

import io.netty.buffer.Unpooled;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.core.BlockPos;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ScrollTest {
    @Test void entireBoardHasOneWorldCutAndAtLeastFourLayers() {
        var boards = new Boards();
        var area = new Area("minecraft:overworld", 0, 0, 0, -64, 384);
        for (int x = 0; x < 3; x++) {
            var pos = new BlockPos(x, 0, 0);
            boards.add(pos, boards.plan(pos, true, area));
        }
        var board = boards.byPos.get(BlockPos.ZERO);
        assertEquals(-64, board.floor());
        board.top = 71;
        board.scroll(false, 4);
        assertEquals(-60, boards.byPos.get(BlockPos.ZERO.east(2)).floor());
        assertTrue(board.scroll(false, 256));
        assertEquals(68, board.floor());
        assertFalse(board.scroll(false, 1));
        board.scroll(true, 7);
        assertEquals(61, board.floor());
        board.scroll(true, 256);
        assertEquals(-64, board.floor());
        assertFalse(board.scroll(true, 4));
    }

    @Test void wireCarriesOnlyPositionAndDirection() {
        var packet = new Scroll(new BlockPos(-120, 74, 29), false);
        var buf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            Scroll.CODEC.encode(buf, packet);
            assertEquals(packet, Scroll.CODEC.decode(buf));
            assertFalse(buf.isReadable());
        } finally { buf.release(); }
    }
}
