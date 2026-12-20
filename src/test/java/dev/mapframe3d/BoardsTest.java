package dev.mapframe3d;

import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class BoardsTest {
    @Test void panIsAtomicPersistsAndOnlyMovesTheSelectedBoardsSource() {
        var board = place(origin, true);
        place(origin.east(), true);
        var other = place(origin.south(3), true);
        board.progress.arrived(map,-20,-4);
        assertTrue(board.progress.fraction(map) > 0);
        assertFalse(boards.pan(board, net.minecraft.core.Direction.EAST, a -> !a.equals(map.offset(2,0))));
        assertEquals(map,board.at(origin));
        assertTrue(board.progress.fraction(map) > 0);
        assertTrue(boards.pan(board, net.minecraft.core.Direction.EAST, a -> true));
        assertEquals(0,board.progress.fraction(map));
        assertEquals(map,other.at(other.core()));
        var saved = Boards.read(boards.save(new CompoundTag(),null),null).byPos.get(origin);
        assertEquals(board.id,saved.id);
        assertEquals(map.offset(1,0),saved.tiles.get(origin));
        assertEquals(map.offset(2,0),saved.tiles.get(origin.east()));
        assertEquals(map.offset(2,-1),saved.at(origin.east().north()));
    }

    @Test void allArrowsAreRelativeToServerFacingAndSurviveTheWire() {
        var buf = new net.minecraft.network.FriendlyByteBuf(io.netty.buffer.Unpooled.buffer());
        try {
            for (var facing : net.minecraft.core.Direction.Plane.HORIZONTAL) {
                var dir = facing;
                for (var arrow : Pan.Arrow.values()) {
                    var packet = new Pan(origin,arrow);
                    Pan.CODEC.encode(buf,packet);
                    assertEquals(dir,Pan.CODEC.decode(buf).direction(facing));
                    dir = dir.getClockWise();
                }
            }
        } finally { buf.release(); }
    }

    private final Boards boards = new Boards();

    @Test void sameLandmarkMovesOneTileInThePressedDirectionForEveryFacing() {
        var board = place(origin, true);
        for (var dir : net.minecraft.core.Direction.Plane.HORIZONTAL) place(origin.relative(dir), true);
        for (var facing : net.minecraft.core.Direction.Plane.HORIZONTAL) {
            var expected = facing;
            for (var arrow : Pan.Arrow.values()) {
                var pan = new Pan(origin, arrow);
                assertTrue(boards.pan(board, pan.sourceShift(facing), a -> true));
                assertEquals(map, board.tiles.get(origin.relative(expected)));
                assertTrue(boards.pan(board, expected, a -> true));
                assertEquals(map, board.tiles.get(origin));
                expected = expected.getClockWise();
            }
        }
    }
    private final BlockPos origin = new BlockPos(-3, 64, 12);
    private final Area map = new Area("minecraft:the_nether", -192, 64, 1, 0, 256);

    private Boards.Board place(BlockPos pos, boolean blank) {
        var plan = boards.plan(pos, blank, map);
        assertNotNull(plan);
        boards.add(pos, plan);
        return plan.board();
    }

    @Test void centerPacketCarriesOnlyThePhysicalTarget() {
        var buf = new net.minecraft.network.FriendlyByteBuf(io.netty.buffer.Unpooled.buffer());
        try {
            var packet = new Pan.Center(origin);
            Pan.Center.CODEC.encode(buf,packet);
            assertEquals(Long.BYTES,buf.readableBytes());
            assertEquals(packet,Pan.Center.CODEC.decode(buf));
        } finally { buf.release(); }
    }

    @Test void centerUsesVanillaMapGridEvenForNegativePositionsAndHoles() {
        var middle = new BlockPos(-65,64,-321);
        var board = place(middle.west(), true);
        place(middle, true);
        place(middle.east(), true);
        boards.remove(middle);
        assertTrue(boards.center(board, a -> true));
        assertEquals(new Area(map.dimension(), -192, -448, 1, 0, 256), board.at(middle));
        assertEquals(board.at(middle).offset(-1, 0), board.tiles.get(middle.west()));
        assertEquals(board.at(middle).offset(1, 0), board.tiles.get(middle.east()));
        assertFalse(boards.center(board, a -> true));
    }

    @Test void evenBoardChoosesNorthwestCenterAndChecksEveryMapBeforeMoving() {
        var board = place(origin, true);
        place(origin.east(), true);
        place(origin.south(), true);
        assertFalse(boards.center(board, a -> a.x() != 320));
        assertEquals(map, board.at(origin));
        assertTrue(boards.center(board, a -> true));
        assertEquals(new Area(map.dimension(), 64, 64, 1, 0, 256), board.at(origin));
        assertEquals(board.at(origin).offset(0,1), board.tiles.get(origin.south()));
    }

    @Test void expansionUsesMapScaleAndDimension() {
        var board = place(origin, false);
        assertNull(boards.plan(origin.east(), false, map));
        assertSame(board, place(origin.east(), true));
        assertEquals(new Area(map.dimension(), 64, 64, 1, 0, 256), board.tiles.get(origin.east()));
        assertEquals(-320, map.minX());
        assertSame(board, boards.byPos.get(origin));
    }

    @Test void holesAndSuccessionSurviveSaving() {
        var board = place(origin, true);
        for (int x = 0; x < 3; x++) for (int z = 0; z < 3; z++) {
            if (x + z > 0) assertSame(board, place(origin.offset(x, 0, z), true));
        }
        BlockPos middle = origin.offset(1, 0, 1);
        boards.remove(middle);
        assertNull(boards.plan(middle, false, map));
        boards.remove(origin);
        assertEquals(origin.south(), board.core());
        var restored = Boards.read(boards.save(new CompoundTag(), null), null);
        assertEquals(boards.world(), restored.world());
        assertEquals(7, restored.byPos.size());
        var next = restored.remove(origin.south());
        assertEquals(origin.south(2), next.core());
        assertEquals(map.offset(1, 1), restored.plan(middle, true, map).area());
        assertNotSame(board, place(origin.west(5), false));
    }

    @Test void disconnectedPiecesKeepOneBoardUntilLastTileLeaves() {
        var board = place(origin, true);
        place(origin.east(), true);
        place(origin.east(2), true);
        boards.remove(origin.east());
        assertSame(board, boards.byPos.get(origin.east(2)));
        boards.remove(origin);
        assertEquals(origin.east(2), board.core());
        boards.remove(origin.east(2));
        assertTrue(boards.byPos.isEmpty());
    }

    @Test void noImplicitBridgeOrOverwrite() {
        place(origin, false);
        place(origin.east(2), false);
        assertNull(boards.plan(origin.east(), true, map));
        assertNull(boards.plan(origin, true, map));
    }

    @Test void boardIdentitySurvivesSavingAndMigratesOldSaves() {
        var board = place(origin, true);
        place(origin.east(), true);
        var restored = Boards.read(boards.save(new CompoundTag(), null), null);
        assertEquals(board.id, restored.byPos.get(origin).id);
        assertSame(restored.byPos.get(origin), restored.byPos.get(origin.east()));
        // 旧档缺 BoardId：读入生成新身份，再次落盘后保持。
        var legacy = boards.save(new CompoundTag(), null);
        for (Tag value : legacy.getList("Boards", Tag.TAG_COMPOUND)) ((CompoundTag) value).remove("BoardId");
        var migrated = Boards.read(legacy, null);
        assertNotEquals(board.id, migrated.byPos.get(origin).id);
        var roundTripped = Boards.read(migrated.save(new CompoundTag(), null), null);
        assertEquals(migrated.byPos.get(origin).id, roundTripped.byPos.get(origin).id);
        assertEquals(migrated.byPos.get(origin.east()).id, roundTripped.byPos.get(origin.east()).id);
    }
}
