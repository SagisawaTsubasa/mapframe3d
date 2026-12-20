package dev.mapframe3d;

import java.util.*;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.*;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.saveddata.SavedData;

/** One index per placement dimension. Chunk unloading must never split a board. */
public final class Boards extends SavedData {
    final Map<BlockPos, Board> byPos = new LinkedHashMap<>();
    final TerrainPush push = new TerrainPush();
    private UUID world = UUID.randomUUID();

    static final class Board {
        final LinkedHashMap<BlockPos, Area> tiles = new LinkedHashMap<>();
        final BoardProgress progress = new BoardProgress();
        UUID id = UUID.randomUUID();
        long nextPan = Long.MIN_VALUE;
        int layers;
        int top;

        // The cut removes layers from below. A full board follows changes to its highest block.
        boolean scroll(boolean more, int step) {
            int bottom = tiles.firstEntry().getValue().bottom();
            int available = Math.max(4, top - bottom + 1);
            int next = Math.clamp(Math.min(layers, available) + (more ? step : -step), 4, available);
            if (next == layers) return false;
            layers = next;
            return true;
        }

        int floor() {
            return Math.max(tiles.firstEntry().getValue().bottom(), top - layers + 1);
        }

        BlockPos core() { return tiles.firstEntry().getKey(); }
        Area at(BlockPos pos) {
            BlockPos first = core();
            return tiles.get(first).offset(pos.getX() - first.getX(), pos.getZ() - first.getZ());
        }
    }

    record Placement(Board board, Area area) {}

    static Boards get(ServerLevel level) {
        return level.getDataStorage().computeIfAbsent(new Factory<>(Boards::new, Boards::read), "mapframe3d");
    }

    UUID world() { return world; }

    Placement plan(BlockPos pos, boolean blank, Area standalone) {
        if (byPos.containsKey(pos)) return null;
        Board adjacent = null;
        for (BlockPos near : List.of(pos.north(), pos.south(), pos.east(), pos.west())) {
            Board other = byPos.get(near);
            if (other == null) continue;
            // A blank tile cannot choose between two independent coordinate systems.
            if (!blank || (adjacent != null && adjacent != other)) return null;
            adjacent = other;
        }
        if (adjacent != null) return new Placement(adjacent, adjacent.at(pos));
        Board board = new Board();
        board.layers = standalone.height();
        board.top = standalone.bottom() + standalone.height() - 1;
        return new Placement(board, standalone);
    }

    void add(BlockPos pos, Placement placement) {
        byPos.put(pos, placement.board);
        placement.board.tiles.put(pos, placement.area);
        push.topologyChanged();
        setDirty();
    }

    boolean pan(Board board, net.minecraft.core.Direction direction, java.util.function.Predicate<Area> allowed) {
        return relocate(board, board.core(), board.at(board.core()).offset(direction.getStepX(), direction.getStepZ()), allowed);
    }

    boolean center(Board board, java.util.function.Predicate<Area> allowed) {
        var xs = board.tiles.keySet().stream().mapToInt(BlockPos::getX).summaryStatistics();
        var zs = board.tiles.keySet().stream().mapToInt(BlockPos::getZ).summaryStatistics();
        // Even spans choose the north/west of the two middle cells. A hole is
        // still a valid reference point for the board's affine map grid.
        int x = Math.floorDiv(xs.getMin() + xs.getMax(), 2);
        int z = Math.floorDiv(zs.getMin() + zs.getMax(), 2);
        var middle = new BlockPos(x, board.core().getY(), z);
        var old = board.at(middle);
        int w = old.width();
        int cx = Math.floorDiv(x + 64, w) * w + w/2 - 64;
        int cz = Math.floorDiv(z + 64, w) * w + w/2 - 64;
        if (cx == old.x() && cz == old.z()) return false;
        return relocate(board, middle, new Area(old.dimension(), cx, cz, old.scale(), old.bottom(), old.height()), allowed);
    }

    private boolean relocate(Board board, BlockPos reference, Area target, java.util.function.Predicate<Area> allowed) {
        var moved = new LinkedHashMap<BlockPos,Area>();
        for (var member : board.tiles.entrySet()) {
            var pos = member.getKey();
            Area area = target.offset(pos.getX() - reference.getX(), pos.getZ() - reference.getZ());
            if (!allowed.test(area)) return false;
            moved.put(member.getKey(), area);
        }
        var retained = new HashSet<>(moved.values());
        for (var old : board.tiles.values()) if (!retained.contains(old)) board.progress.remove(old);
        board.tiles.putAll(moved);
        push.moved(board);
        setDirty();
        return true;
    }

    Board remove(BlockPos pos) {
        Board board = byPos.remove(pos);
        if (board != null) {
            board.progress.remove(board.tiles.remove(pos));
            push.topologyChanged();
            setDirty();
        }
        return board;
    }

    void sync(ServerLevel level, Board board) {
        if (board == null) return;
        for (BlockPos pos : board.tiles.keySet()) {
            if (level.hasChunkAt(pos) && level.getBlockEntity(pos) instanceof TileEntity tile)
                tile.update(this, board);
        }
    }

    @Override public CompoundTag save(CompoundTag tag, HolderLookup.Provider lookup) {
        tag.putUUID("World", world);
        ListTag entries = new ListTag();
        for (Board board : new LinkedHashSet<>(byPos.values())) {
            CompoundTag entry = board.tiles.firstEntry().getValue().save();
            entry.putUUID("BoardId", board.id);
            entry.putLongArray("Order", board.tiles.keySet().stream().mapToLong(BlockPos::asLong).toArray());
            entry.putInt("Layers", board.layers);
            entry.putInt("Top", board.top);
            entries.add(entry);
        }
        tag.put("Boards", entries);
        return tag;
    }

    static Boards read(CompoundTag tag, HolderLookup.Provider lookup) {
        Boards data = new Boards();
        data.world = tag.getUUID("World");
        for (Tag value : tag.getList("Boards", Tag.TAG_COMPOUND)) {
            CompoundTag entry = (CompoundTag) value;
            Board board = new Board();
            if (entry.hasUUID("BoardId")) board.id = entry.getUUID("BoardId");
            board.layers = entry.getInt("Layers");
            board.top = entry.getInt("Top");
            for (long key : entry.getLongArray("Order")) {
                BlockPos pos = BlockPos.of(key);
                board.tiles.put(pos, board.tiles.isEmpty() ? Area.read(entry) : board.at(pos));
                data.byPos.put(pos, board);
            }
        }
        return data;
    }
}
