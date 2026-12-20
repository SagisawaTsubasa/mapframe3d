package dev.mapframe3d.client;

import dev.mapframe3d.Pan;
import dev.mapframe3d.Scroll;
import net.minecraft.core.BlockPos;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class BoardControlsTest {
    private final BlockPos pos = new BlockPos(3, 12, -4);

    @Test void requestArrowMovesImmediatelyOnlyOnTheTargetAndExpiresWithoutAReply() {
        var up = new BoardControls.Pulse(new Pan(pos,Pan.Arrow.UP),100);
        var down = new BoardControls.Pulse(new Pan(pos,Pan.Arrow.DOWN),100);
        assertEquals(9,up.offset(pos,100));
        assertEquals(0,down.offset(pos,100));
        assertEquals(0,up.offset(pos,499_999_999L));
        assertEquals(9,down.offset(pos,499_999_999L));
        assertEquals(-1,up.offset(pos.south(),100));
        assertEquals(-1,down.offset(pos,500_000_100L));
    }

    @Test void onlyControlAdjustsAndSelectionNeverSendsAPacket() {
        for (var mode : BoardControls.values()) {
            for (boolean up : new boolean[]{true,false}) {
                var plain = mode.wheel(pos,up,false,false);
                assertFalse(plain.consumed());
                assertNull(plain.mode());
                assertNull(plain.packet());
                var select = mode.wheel(pos,up,true,false);
                assertTrue(select.consumed());
                assertNull(select.packet());
                assertNotSame(mode,select.mode());
                assertSame(mode,select.mode().wheel(pos,!up,true,false).mode());
                assertFalse(mode.wheel(pos,up,true,true).consumed());
                assertFalse(mode.wheel(null,up,false,true).consumed());
            }
        }
    }

    @Test void heightAndHorizontalAreRelativeToTheSelectedMode() {
        var mode = BoardControls.HEIGHT;
        assertEquals(new Scroll(pos,true), mode.wheel(pos,true,false,true).packet());
        assertEquals(new Scroll(pos,false), mode.wheel(pos,false,false,true).packet());
        mode = mode.wheel(pos,true,true,false).mode();
        assertSame(BoardControls.HORIZONTAL,mode);
        assertEquals(new Pan(pos,Pan.Arrow.UP), mode.wheel(pos,true,false,true).packet());
        assertEquals(new Pan(pos,Pan.Arrow.DOWN), mode.wheel(pos,false,false,true).packet());
        assertTrue(mode.wheel(pos,true,false,true).consumed());
        assertSame(BoardControls.CENTER,mode.wheel(pos,true,true,false).mode());
    }

    @Test void centerOnlyOnUseAndNeverByScrolling() {
        var mode = BoardControls.CENTER;
        assertNull(mode.wheel(pos,true,false,true).packet());
        assertNull(mode.wheel(pos,false,false,true).packet());
        assertSame(BoardControls.HEIGHT,mode.wheel(pos,true,true,false).mode());
        assertEquals(new Pan.Center(pos),mode.use(pos));
        assertNull(mode.use(null));
        assertNull(BoardControls.HEIGHT.use(pos));
        assertNull(BoardControls.HORIZONTAL.use(pos));
    }
}
