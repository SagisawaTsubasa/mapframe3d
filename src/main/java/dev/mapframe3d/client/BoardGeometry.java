package dev.mapframe3d.client;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.*;
import net.minecraft.world.level.ChunkPos;
import org.joml.Vector3f;

/** Assembles a complete replacement on a worker. Inputs stay in tile coordinates
 * and contain the original open edges, including while another tile covers them. */
final class BoardGeometry {
    record Tile(int dx, int dz, TileVolume volume, List<TerrainMesh.LayerData> layers, boolean complete) {}
    record Layer(int index, int stride, byte[] bytes, Vector3f[] centers, int[] materials,
                 FaceRanges ranges, int[] starts, byte[] waterDirections) {
        Layer(int index, int stride, byte[] bytes, Vector3f[] centers, int[] materials) {
            this(index, stride, bytes, centers, materials, null, null, null);
        }
        int count() { return bytes.length / stride; }

        Layer prepareUpload() {
            return prepareUpload(null);
        }

        Layer prepareUpload(CutoutCoverage coverage) {
            // Reverse liquid faces frequently have exactly the same centroid.
            // Only consecutive equal keys can be grouped without moving a tie.
            if (centers != null && centers.length > 1) {
                int groups = 1;
                for (int i = 1; i < centers.length; i++)
                    if (!Objects.equals(centers[i],centers[i-1])) groups++;
                if (groups < centers.length) {
                    var unique = new Vector3f[groups];
                    var offsets = new int[groups+1];
                    unique[0] = centers[0];
                    for (int i = 1, k = 0; i < centers.length; i++) {
                        if (Objects.equals(centers[i],centers[i-1])) continue;
                        unique[++k] = centers[i];
                        offsets[k] = i;
                    }
                    offsets[groups] = centers.length;
                    return new Layer(index,stride,bytes,unique,null,null,offsets,waterDirections);
                }
            }
            var faces = centers == null && count() >= 1024 ? FaceRanges.pack(bytes, stride,
                coverage != null && coverage.accepts(index) ? coverage : null, coverage != null) : null;
            return new Layer(index, stride, bytes, centers, null, faces, null, waterDirections);
        }
    }
    private record Part(Tile tile, TerrainMesh.LayerData data, BitSet keep) {}
    private final List<Tile> tiles;
    private final Map<Long, Tile> joined = new HashMap<>();
    private final Map<Integer, BoardShell> shells = new HashMap<>();
    private final Map<Tile,BoardShell> previews = new IdentityHashMap<>();
    private final Map<Long,Integer> edges;
    private final int cut;
    private final Set<Integer> sorted;
    private final boolean fog;
    private final int waterOffset;
    private int waterQuads, waterSides, waterSeams;

    boolean waterMapped() { return waterOffset >= 0; }
    int waterQuads() { return waterQuads; }
    int waterSides() { return waterSides; }
    int waterSeams() { return waterSeams; }

    BoardGeometry(List<Tile> tiles, int cut, Set<Integer> sorted, boolean fog, Map<Long,Integer> edges) {
        this(tiles, cut, sorted, fog, edges, -1);
    }

    BoardGeometry(List<Tile> tiles, int cut, Set<Integer> sorted, boolean fog, Map<Long,Integer> edges, int waterOffset) {
        this.waterOffset = waterOffset;
        this.tiles = tiles;
        this.cut = cut;
        this.sorted = sorted;
        this.fog = fog;
        this.edges = edges;
    }

    private volatile boolean cancelled;

    void cancel() { cancelled = true; }

    void checkActive() {
        if (cancelled) throw new java.util.concurrent.CancellationException();
    }

    List<Layer> build() {
        checkActive();
        for (Tile tile : tiles) {
            checkActive();
            var grid = tile.volume.grid;
            if (!tile.complete) {
                // A preview can already seal its own cavities. Never use it to remove
                // a neighbor's wall before the requested resolution is available.
                var local = new BoardShell(cut / grid.step(), grid.rows());
                tile.volume.addTo(local, tile.dx * grid.columns(), tile.dz * grid.columns());
                local.connect(this::checkActive);
                previews.put(tile, local);
                continue;
            }
            joined.put(ChunkPos.asLong(tile.dx, tile.dz), tile);
            var shell = shells.computeIfAbsent(grid.step(), step -> new BoardShell(cut / step, grid.rows()));
            tile.volume.addTo(shell, tile.dx * grid.columns(), tile.dz * grid.columns());
        }
        shells.values().forEach(shell -> shell.connect(this::checkActive));
        Map<Integer, List<Part>> parts = new TreeMap<>();
        for (Tile tile : tiles) {
            var grid = tile.volume.grid;
            BoardShell shell = tile.complete ? shells.get(grid.step()) : previews.get(tile);
            for (var data : tile.layers) {
                checkActive();
                var vertices = ByteBuffer.wrap(data.vertices()).order(ByteOrder.nativeOrder());
                var keep = new BitSet(data.owners().length);
                for (int q = 0; q < data.owners().length; q++) {
                    long cell = data.owners()[q];
                    if (cell == QuadCells.FOG ? fog : visible(tile, shell, vertices, data.vertexSize(), q, cell))
                        keep.set(q);
                }
                if (!keep.isEmpty()) parts.computeIfAbsent(data.layerIndex(), l -> new ArrayList<>())
                    .add(new Part(tile, data, keep));
            }
        }
        List<Layer> out = new ArrayList<>();
        parts.forEach((index, pieces) -> out.add(merge(index, pieces)));
        return out;
    }

    // Return the face on the cell boundary, including both windings of a fluid
    // side inset by 0.001. Never infer an axis for crossed plants or interior planes.
    static int face(ByteBuffer data, int stride, int q, long cell, Sampling grid) {
        int base = q * 4 * stride;
        for (int axis = 0; axis < 3; axis++) {
            int offset = base + axis * 4;
            float first = data.getFloat(offset);
            if (first != data.getFloat(offset + stride) || first != data.getFloat(offset + 2 * stride)
                || first != data.getFloat(offset + 3 * stride)) continue;
            int at = axis == 0 ? QuadCells.x(cell) : axis == 1 ? QuadCells.y(cell) : QuadCells.z(cell);
            int span = axis == 1 ? grid.rise(at) : grid.span(at);
            float d = first * grid.width() - at * grid.step();
            float tolerance = (cell & QuadCells.FLUID) != 0 ? span * 0.002F : 0.0001F;
            if (Math.abs(d) <= tolerance) return -(axis + 1);
            if (Math.abs(d - span) <= tolerance) return axis + 1;
        }
        return 0;
    }

    private boolean visible(Tile tile, BoardShell shell, ByteBuffer data, int stride, int q, long cell) {
        Sampling grid = tile.volume.grid;
        int i = QuadCells.x(cell), j = QuadCells.y(cell), k = QuadCells.z(cell);
        if (j < cut / grid.step()) return false;
        int side = face(data, stride, q, cell, grid);
        if (side == -2 && j == cut / grid.step()) return false;
        int n = grid.columns();
        int x = tile.dx * n + i, z = tile.dz * n + k;
        if ((cell & QuadCells.FULL) == 0 && !shell.exterior(x, j, z) && !tile.volume.wall(i,j,k)) return false;
        if (side == 0) return true;
        int a = i + (side == -1 ? -1 : side == 1 ? 1 : 0);
        int b = j + (side == -2 ? -1 : side == 2 ? 1 : 0);
        int c = k + (side == -3 ? -1 : side == 3 ? 1 : 0);
        if ((cell & QuadCells.FULL) != 0 && !shell.exterior(tile.dx * n + a, b, tile.dz * n + c))
            return false;
        if (a >= 0 && a < n && c >= 0 && c < n) return true;
        Tile near = tile.complete ? joined.get(ChunkPos.asLong(tile.dx + Math.floorDiv(a, n),
            tile.dz + Math.floorDiv(c, n))) : null;
        if (near == null || near.volume.grid.step() != grid.step()) {
            if (edges != null) {
                int sx = tile.volume.area.minX() + i * grid.step(), sz = tile.volume.area.minZ() + k * grid.step();
                edges.merge(ChunkPos.asLong(sx >> 4, sz >> 4), 1, Integer::sum);
            }
            return true;
        }
        a = Math.floorMod(a,n);
        c = Math.floorMod(c,n);
        if (near.volume.wall(a,b,c)) return false;
        var own = tile.volume.state(i,j,k);
        var other = near.volume.state(a,b,c);
        if (own == null || other == null) return true;
        if ((cell & QuadCells.FLUID) != 0)
            return !own.getFluidState().getType().isSame(other.getFluidState().getType());
        return !own.skipRendering(other, switch (side) {
            case -1 -> net.minecraft.core.Direction.WEST;
            case 1 -> net.minecraft.core.Direction.EAST;
            case -3 -> net.minecraft.core.Direction.NORTH;
            default -> net.minecraft.core.Direction.SOUTH;
        });
    }

    static float height(float y, int width, int cut) {
        return Math.max(0, y - (float) cut / width);
    }

    private float waterHeight(Tile tile, int x, int y, int z) {
        Sampling grid = tile.volume.grid;
        int n = grid.columns();
        Tile neighbor = joined.get(ChunkPos.asLong(tile.dx + Math.floorDiv(x,n), tile.dz + Math.floorDiv(z,n)));
        if (neighbor == null || !neighbor.volume.grid.equals(grid)) return Float.NaN;
        int i = Math.floorMod(x,n), k = Math.floorMod(z,n);
        var state = neighbor.volume.state(i,y,k);
        if (state == null) return 0;
        var water = net.minecraft.world.level.material.Fluids.WATER;
        var fluid = state.getFluidState();
        if (!water.isSame(fluid.getType())) return state.isSolid() ? -1 : 0;
        var above = neighbor.volume.state(i,y+1,k);
        return above != null && water.isSame(above.getFluidState().getType()) ? 1 : fluid.getOwnHeight();
    }

    private Layer merge(int index, List<Part> parts) {
        int stride = parts.getFirst().data.vertexSize();
        int quads = 0;
        for (var part : parts) {
            if (stride != part.data.vertexSize()) throw new IllegalStateException("Mixed board formats");
            quads = Math.addExact(quads, part.keep.cardinality());
        }
        byte[] bytes = new byte[Math.multiplyExact(quads, stride * 4)];
        ByteBuffer out = ByteBuffer.wrap(bytes).order(ByteOrder.nativeOrder());
        Vector3f[] centers = sorted.contains(index) ? new Vector3f[quads] : null;
        int[] materials = centers == null ? new int[quads] : null;
        byte[] directions = null;
        int planar = 0;
        int dest = 0;
        for (var part : parts) {
            checkActive();
            Tile tile = part.tile;
            int width = tile.volume.grid.width();
            WaterSeam.Heights heights = (x,y,z) -> waterHeight(tile,x,y,z);
            for (int q = part.keep.nextSetBit(0); q >= 0; q = part.keep.nextSetBit(q+1)) {
                int offset = dest * stride * 4;
                System.arraycopy(part.data.vertices(), q * stride * 4, bytes, offset, stride * 4);
                int floor = part.data.owners()[q] == QuadCells.FOG ? 0 : cut;
                long owner = part.data.owners()[q];
                if (tile.complete && joined.size() > 1 && WaterMaterial.water(owner)
                    && WaterSeam.join(out,offset,stride,owner,tile.volume.grid,heights)) waterSeams++;
                if (materials != null && owner != QuadCells.FOG && (owner & QuadCells.FULL) != 0)
                    materials[dest] = 1 + (int) (owner >>> 42);
                for (int v = offset; v < offset + stride * 4; v += stride) {
                    out.putFloat(v, out.getFloat(v) + tile.dx);
                    out.putFloat(v + 4, height(out.getFloat(v + 4), width, floor));
                    out.putFloat(v + 8, out.getFloat(v + 8) + tile.dz);
                }
                if (centers != null) {
                    int opposite = offset + stride * 2;
                    if (WaterMaterial.apply(out, offset, stride, waterOffset, owner)) {
                        waterQuads++;
                        // Only the known static material is safe to test before the vertex shader.
                        if (quads >= 8192) {
                            if (directions == null) directions = new byte[quads];
                            directions[dest] = (byte) FaceRanges.direction(out, offset, stride);
                            if (directions[dest] != 0) planar++;
                        }
                        if (out.getFloat(offset) == out.getFloat(opposite)
                            || out.getFloat(offset+8) == out.getFloat(opposite+8)) waterSides++;
                    }
                    float x = (out.getFloat(offset) + out.getFloat(opposite)) / 2;
                    float y = (out.getFloat(offset+4) + out.getFloat(opposite+4)) / 2;
                    float z = (out.getFloat(offset+8) + out.getFloat(opposite+8)) / 2;
                    var last = dest == 0 ? null : centers[dest-1];
                    centers[dest] = last != null && last.equals(x,y,z) ? last : new Vector3f(x,y,z);
                }
                dest++;
            }
        }
        return new Layer(index, stride, bytes, centers, materials, null, null,
            planar >= 4096 ? directions : null);
    }
}
