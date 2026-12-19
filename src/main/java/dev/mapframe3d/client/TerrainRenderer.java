package dev.mapframe3d.client;

import com.google.common.hash.Hashing;
import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.platform.TextureUtil;
import com.mojang.blaze3d.vertex.VertexBuffer;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.logging.LogUtils;
import dev.mapframe3d.*;
import it.unimi.dsi.fastutil.longs.*;
import java.nio.FloatBuffer;
import java.util.*;
import java.util.concurrent.*;
import net.neoforged.neoforge.client.event.RenderFrameEvent;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.core.BlockPos;
import net.minecraft.server.packs.resources.ResourceManagerReloadListener;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.client.event.RegisterClientReloadListenersEvent;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent.Stage;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.level.LevelEvent;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL13;
import org.slf4j.Logger;

/** Draw in the matching world pass, including Iris shadow passes. */
final class TerrainRenderer {
    private static final Logger LOG = LogUtils.getLogger();
    private static final float BASE = 1.0F / 16;
    /** Per-frame time budget for staged mesh work: the coarse pass is cheap and heavy
     *  refinement spreads over frames instead of landing as two fixed compiles. */
    private static final long BUILD_BUDGET_NANOS = 4_000_000;
    private static TerrainRenderer active;
    private final Map<BlockPos, Display> displays = new LinkedHashMap<>();
    private final Map<Object, BoardBucket> buckets = new HashMap<>();
    private final ClientTerrain terrain = new ClientTerrain(this::changed,
        preview -> displays.values().forEach(display -> display.preview(preview)));
    private final LodStore lods = new LodStore();
    private final SurfaceStore surfaces = new SurfaceStore(java.nio.file.Path.of("mapframe3d","lod","v1","surfaces"));
    private final Cleanup cleanup = new Cleanup();
    private boolean updated;
    private int cursor;
    private final ExecutorService preprocess = Executors.newFixedThreadPool(
        Math.clamp(Runtime.getRuntime().availableProcessors() - 2, 1, 4),
        Thread.ofPlatform().daemon().name("mapframe3d-volume-", 0).factory());
    private CompletableFuture<Long> atlasLayout;
    private final ExecutorService assembly = Executors.newSingleThreadExecutor(
        Thread.ofPlatform().daemon().name("mapframe3d-assembly").factory());
    private final FrozenAtlas atlas = new FrozenAtlas();
    private final UploadBudget uploads = new UploadBudget();
    private int uploadCursor;

    TerrainRenderer(IEventBus bus) {
        active = this;
        NeoForge.EVENT_BUS.addListener((Terrain.Release event) -> {
            for (var display : displays.values()) if (!display.previews.isEmpty())
                event.forEach(display.previews::remove);
        });
        NeoForge.EVENT_BUS.addListener((net.neoforged.neoforge.client.event.ClientTickEvent.Post tick) -> {
            var sweep = cleanup.update(Minecraft.getInstance().level != null && MapFrame3D.CLEAN.get());
            if (sweep != null) {
                terrain.scheduleClean(sweep);
                lods.scheduleClean(sweep);
            }
        });
        NeoForge.EVENT_BUS.addListener((RenderFrameEvent.Pre frame) -> {
            updated = false;
            atlas.beginFrame();
        });
        NeoForge.EVENT_BUS.addListener(this::visible);
        NeoForge.EVENT_BUS.addListener(this::render);
        NeoForge.EVENT_BUS.addListener(this::unload);
        NeoForge.EVENT_BUS.addListener(this::members);
        bus.addListener(this::registerReload);
    }

    /** There can be three different levels in flight. Only count what was actually published. */
    static ExportData.Scene sceneSummary() {
        var renderer = active;
        var scene = new ExportData.Scene();
        if (renderer == null) return scene;
        scene.confirmedChunks = renderer.terrain.confirmedChunks();
        // Report the same frame as recentFrames, including a zero when a
        // board was out of view. The last draw of a layer can be much older.
        var frame = RenderMetrics.lastCompleted();
        if (frame != null) {
            scene.waterCulledMain = frame.waterCulledMain();
            scene.frustumCulledMain = frame.frustumCulledMain();
        }
        if (renderer.atlasLayout != null && renderer.atlasLayout.state() == Future.State.SUCCESS)
            scene.atlasLayout = Long.toHexString(renderer.atlasLayout.resultNow());
        scene.requestedTextureEdge = MapFrame3D.TEXTURE.get();
        scene.shaderWaterRequested = MapFrame3D.SHADER_WATER.get();
        for (var board : renderer.buckets.values()) {
            if (board.members.isEmpty()) continue;
            scene.boards++;
            var shown = new TreeMap<Integer,Integer>();
            int building = 0;
            if (!board.slots.isEmpty()) {
                boolean live = board.page == 0 || !board.liveLayers.isEmpty();
                scene.liveAtlas |= live;
                scene.textureEdge = Math.max(scene.textureEdge, live ? 16 : board.publishedEdge);
                scene.boardAtlas.add(new ExportData.Scene.Atlas(board.key.toString(),
                    board.page == 0 ? 0 : board.publishedEdge, board.liveLayers));
            }
            scene.shaderWaterQuads += board.waterQuads;
            scene.shaderWaterSides += board.waterSides;
            scene.waterSeamQuads += board.waterSeams;
            if (board.waterMapped) scene.shaderWaterBoards++;
            for (var slot : board.slots.values()) {
                scene.transparentQuads += slot.transparentQuads();
                scene.transparentSortKeys += slot.transparentSortKeys();
                scene.transparentIndexBytes += slot.indexBytes();
            }
            for (var display : board.members) {
                if (display.tile.isRemoved()) continue;
                if (display.build != null) building++;
                scene.tiles++;
                for (var preview : display.previews.values())
                    scene.previewChunks.merge(preview.level(), 1, Integer::sum);
                scene.coverage(display.area, display.chunks);
                if (display.published == null) continue;
                shown.merge(display.published.level(), 1, Integer::sum);
                scene.record(display.published);
                if (display.published == display.picture && display.joined && display.complete()) scene.readyTiles++;
            }
            scene.boardLod.add(new ExportData.Scene.Lod(board.key.toString(), board.lod.distance(),
                board.lod.target(), board.assembling.size(), building, shown));
        }
        return scene;
    }

    static MapPointer.Hit point(Vec3 eye, Vec3 direction, double range) {
        if (active == null) return null;
        MapPointer.Hit best = null;
        for (var display : active.displays.values()) {
            if (display.published == null || display.tile.isRemoved() || display.bucket == null) continue;
            var volume = display.published.volume();
            var hit = MapPointer.trace(volume.area, display.tile.getBlockPos(), display.bucket.publishedCut,
                BASE, eye, direction, range, volume.grid.step(),
                (i,k) -> volume.grid.hasOwner(volume.area,volume.chunks,i,k), (x,y,z) -> {
                    var chunk = volume.chunks.get(ChunkPos.asLong(x >> 4,z >> 4));
                    return chunk != null && chunk != Snapshot.FOG && !chunk.state(x,y,z).isAir();
                });
            if (hit != null) {
                best = hit;
                range = hit.distance();
            }
        }
        return best;
    }

    private void registerReload(RegisterClientReloadListenersEvent event) {
        event.registerReloadListener((ResourceManagerReloadListener) manager -> {
            displays.values().forEach(Display::invalidate);
            buckets.values().forEach(BoardBucket::dispose);
            buckets.clear();
            atlas.close();
            atlasLayout = null;
            LodStore.forget();
        });
    }

    private void visible(TileEntity.Visible event) {
        Display current = displays.get(event.tile.getBlockPos());
        if (current != null && current.tile == event.tile) return;
        Display old = displays.put(event.tile.getBlockPos(), new Display(event.tile));
        if (old != null) old.dispose();
    }

    private void unload(LevelEvent.Unload event) {
        if (event.getLevel() instanceof ClientLevel) {
            RenderMetrics.reset();
            uploads.close();
            displays.values().forEach(Display::dispose);
            displays.clear();
            buckets.values().forEach(BoardBucket::dispose);
            buckets.clear();
            atlas.close();
        }
    }

    /** The tick thread owns transitions. Workers can abandon a queued or active sweep. */
    static final class Cleanup {
        private volatile Object active;

        java.util.function.BooleanSupplier update(boolean enabled) {
            if (!enabled) active = null;
            if (!enabled || active != null) return null;
            Object generation = new Object();
            active = generation;
            return () -> active == generation;
        }
    }

    private void changed(Terrain.Key key, Snapshot value) {
        for (Display display : displays.values()) display.accept(key, value);
    }

    /** Board membership changed; re-bucket displays. ClientTerrain's own handler runs
     *  first (its listeners register before this class'), so the registry is fresh. */
    private void members(BoardMembers.Members event) {
        displays.values().forEach(Display::refreshBoard);
    }

    private void render(RenderLevelStageEvent event) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || displays.isEmpty()) return;
        Stage stage = event.getStage();
        RenderType layer = null;
        for (RenderType candidate : RenderType.chunkBufferLayers()) {
            if (Stage.fromRenderType(candidate) == stage) layer = candidate;
        }
        if (layer == null) {
            if (stage == Stage.AFTER_BLOCK_ENTITIES) draw(event, mc, null);
            return;
        }

        // Vanilla dispatches before clearRenderState. Sodium dispatches after cleanup,
        // with the lightmap unbound, depth disabled and possibly another layer's shader.
        boolean bindLayer = RenderSystem.getShaderTexture(2) == 0;
        var previousShader = RenderSystem.getShader();
        int previousAtlas = RenderSystem.getShaderTexture(0);
        int active = GlStateManager._getActiveTexture();
        RenderSystem.activeTexture(GL13.GL_TEXTURE0);
        int bound = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        try {
            if (bindLayer) layer.setupRenderState();
            draw(event, mc, layer);
        } finally {
            VertexBuffer.unbind();
            if (bindLayer) {
                layer.clearRenderState();
                RenderSystem.setShader(() -> previousShader);
            }
            // Iris binds sampler 0 directly. Restore both the shader slot and the GL binding.
            RenderSystem.setShaderTexture(0, previousAtlas);
            RenderSystem.activeTexture(GL13.GL_TEXTURE0);
            RenderSystem.bindTexture(bound);
            RenderSystem.activeTexture(active);
        }
    }

    private void update(Minecraft mc, Vec3 camera) {
        // Iris can dispatch the very same terrain stage for shadow and main passes.
        // Both consume the same picture and a single per-frame model budget.
        if (updated) return;
        updated = true;
        for (var it = displays.values().iterator(); it.hasNext();) {
            Display display = it.next();
            TileEntity tile = display.tile;
            if (tile.isRemoved() || tile.getLevel() != mc.level) {
                display.dispose();
                it.remove();
            } else if (tile.area() != null && tile.world() != null) {
                display.prepare();
            }
        }
        if (displays.isEmpty()) {
            atlas.close();
            uploads.close();
        }
        int base = MapFrame3D.BASE.get();
        int[] steps = {1, base * MapFrame3D.L1.get(), base * MapFrame3D.L2.get()};
        int range = MapFrame3D.DISTANCE.get();
        long now = System.nanoTime();
        for (var bucket : buckets.values()) {
            if (bucket.members.isEmpty()) continue;
            var first = bucket.members.getFirst();
            double distance = first.board.distance(camera, first.tile.getBlockPos(),
                BASE + first.area.height() * (double) bucket.scale);
            int target = bucket.lod.update(distance, range, now);
            for (var display : bucket.members) display.select(target, steps);
            bucket.waitingForPreview = bucket.lod.waitForPreview(
                bucket.members.stream().anyMatch(d -> !d.full(d.published)), now);
        }
        var work = new ArrayList<>(displays.values());
        long deadline = System.nanoTime() + BUILD_BUDGET_NANOS;
        for (int i = 0; i < work.size() && System.nanoTime() < deadline; i++) {
            cursor = (cursor + 1) % work.size();
            var display = work.get(cursor);
            if (display.area != null) display.advance(mc.level, deadline);
        }
        var ready = new ArrayList<BoardBucket>();
        for (var it = buckets.values().iterator(); it.hasNext();) {
            var board = it.next();
            if (board.members.isEmpty()) {
                board.dispose();
                it.remove();
            } else ready.add(board);
        }
        uploads.beginFrame();
        for (int i = 0; i < ready.size(); i++) ready.get((uploadCursor + i) % ready.size()).flush(camera);
        if (!ready.isEmpty()) uploadCursor = (uploadCursor + 1) % ready.size();
    }

    private void drawPreviews(RenderLevelStageEvent event, Minecraft mc, Vec3 camera) {
        var pose = event.getPoseStack();
        int count = 0;
        var buffers = mc.renderBuffers().bufferSource();
        RenderType layer = null;
        for (var display : displays.values()) {
            if (display.previews.isEmpty() || !display.visible(event)) continue;
            if (layer == null) layer = RenderType.entityCutoutNoCull(net.minecraft.world.inventory.InventoryMenu.BLOCK_ATLAS);
            var pos = display.tile.getBlockPos();
            pose.pushPose();
            try {
                pose.translate(pos.getX() - camera.x, pos.getY() + BASE - camera.y, pos.getZ() - camera.z);
                float scale = 1f / display.area.width();
                pose.scale(scale, scale, scale);
                var vertices = buffers.getBuffer(layer);
                for (var preview : display.previews.values())
                    count += PreviewSurface.draw(mc, vertices, pose.last(), preview, display.area, display.tile.floor());
            } finally {
                pose.popPose();
            }
        }
        if (layer != null) {
            buffers.endBatch(layer);
            if (RenderMetrics.sink != null) RenderMetrics.sink.submitted(layer, count);
        }
    }

    private void draw(RenderLevelStageEvent event, Minecraft mc, RenderType layer) {
        Vec3 camera = event.getCamera().getPosition();
        if (event.getStage() == Stage.AFTER_SOLID_BLOCKS)
            update(mc, mc.gameRenderer.getMainCamera().getPosition());
        if (layer == null) {
            drawPreviews(event, mc, camera);
            for (var display : displays.values()) {
                var picture = display.published;
                if (picture == null || picture.level() != 0 || !display.visible(event)) continue;
                var tile = display.tile;
                var pos = tile.getBlockPos();
                var pose = event.getPoseStack();
                float scale = picture.volume().grid.scale();
                pose.pushPose();
                try {
                    pose.translate(pos.getX() - camera.x, pos.getY() + BASE - camera.y, pos.getZ() - camera.z);
                    pose.scale(scale, scale, scale);
                    for (var mesh : picture.meshes().values()) mesh.blockEntities(tile, pose);
                } finally { pose.popPose(); }
            }
            return;
        }
        if (RenderSystem.getShader() == null) return;
        List<BoardBucket> visible = new ArrayList<>();
        for (var board : buckets.values()) {
            if (!board.slots.containsKey(layer)) continue;
            for (Display display : board.members) if (display.visible(event)) {
                visible.add(board);
                break;
            }
        }
        if (visible.isEmpty()) return;
        if (layer.sortOnUpload()) visible.sort(Comparator.comparingDouble((BoardBucket board) ->
            camera.distanceToSqr(Vec3.atCenterOf(board.anchor))).reversed());
        for (var board : visible) {
            atlas.select(mc, layer, board.liveLayers.containsKey(RenderType.chunkBufferLayers().indexOf(layer))
                ? 0 : board.page);
            var eye = board.eye(camera);
            var model = event.getModelViewMatrix();
            if (RenderSystem.getShader().CHUNK_OFFSET == null)
                model = new Matrix4f(model).translate(-eye.x, -eye.y, -eye.z);
            drawPart(board.slots.get(layer), model, event.getProjectionMatrix(), eye, board.memory);
        }
    }

    /** Bucket identity: the board id, or the lone tile until the member list arrives. */
    private Object bucketKey(Display display) {
        UUID id = display.board == null ? null : display.board.board();
        return id != null ? id : Long.valueOf(display.tile.getBlockPos().asLong());
    }

    private BoardBucket bucketFor(Display display) {
        Object key = bucketKey(display);
        var bucket = buckets.get(key);
        if (bucket == null) {
            bucket = new BoardBucket(key, display.tile.getBlockPos(), display.area.width());
            buckets.put(key, bucket);
        }
        display.bucket = bucket;
        return bucket;
    }

    /** Next LOD stage for a chunk walking the coarse-to-fine ladder toward the target:
     *  a chunk with no mesh, one finer than the target, or one sitting at the target but
     *  marked dirty (its context changed) restarts at the coarsest level — every rebuild
     *  shows LOD2 first — while a coarser chunk advances one level per pass. */
    static int nextStage(int[] ladder, int current, int target) {
        if (ladder.length == 0) return target;
        if (current <= 0 || current <= target) return ladder[0];
        for (int i = 0; i + 1 < ladder.length; i++)
            if (ladder[i] == current) return ladder[i + 1];
        return target;
    }

    private void drawPart(TerrainMesh.Layer part, Matrix4f model, Matrix4f projection,
                                 Vector3f eye, ByteBufferBuilder indices) {
        var offset = RenderSystem.getShader().CHUNK_OFFSET;
        if (offset != null) offset.set(-eye.x, -eye.y, -eye.z);
        try {
            part.draw(model, projection, eye, indices, atlas.materials, uploads);
        } finally {
            if (offset != null) offset.set(0.0F, 0.0F, 0.0F);
        }
    }

    /** Rewrite baked tile-local positions into the anchor tile's board frame: one sandbox
     *  tile spans one unit, so each vertex's x/z gains the owning tile's offset. Y never
     *  moves: boards assume their tiles sit level (Piece carries no y offset). */
    static void carryIntoBoardFrame(FloatBuffer frame, int strideFloats, int firstVertex,
                                    int vertexCount, float offsetX, float offsetZ) {
        for (int v = 0; v < vertexCount; v++) {
            int i = (firstVertex + v) * strideFloats;
            frame.put(i, frame.get(i) + offsetX);
            frame.put(i + 2, frame.get(i + 2) + offsetZ);
        }
    }

    /** Chunk radius whose columns a coarse cell can sample across a seam: accept's
     *  neighbor marking, dirtySeam's band and contextHash's dependency radius all derive
     *  from this one formula, so the invalidation band can never be narrower than what
     *  the meshes actually read. */
    static int seamRadius(int coarsestStep) {
        return Math.max(1, Math.ceilDiv(coarsestStep * 2, 16));
    }

    /** The neighbor context of one chunk's content key (Display.contextHash is the
     *  instance wrapper): snapshot versions across the stage's dependency radius plus a
     *  chunk-level own-snapshot lookup with a presence bit per slot, since the cell-level
     *  routing query cannot represent straddle chunks. Static so headless tests pin it. */
    static long contextHash(Long2ObjectMap<Snapshot> chunks, Area area,
                            TerrainView.Neighbor neighbor, ChunkPos pos, int step) {
        int radius = seamRadius(step);
        var hasher = Hashing.sha256().newHasher();
        for (int x = pos.x - radius; x <= pos.x + radius; x++)
            for (int z = pos.z - radius; z <= pos.z + radius; z++) {
                var near = TerrainView.chunk(chunks, area, neighbor, x << 4, z << 4);
                long version = near == null ? 0 : near.version();
                hasher.putLong(version);
                var own = chunks.get(ChunkPos.asLong(x, z));
                hasher.putBoolean(own != null);
                if (own != null) hasher.putLong(own.version());
            }
        return hasher.hash().asLong();
    }

    /** Within chunkRadius chunk origins of the rectangle — the same band Display.dirtySeam
     *  uses when member chunks arrive, sized by seamRadius. Arithmetic shift keeps negative
     *  coordinates flooring. */
    static boolean inSeamBand(ChunkPos pos, BoardIndex.Member rect, int chunkRadius) {
        return pos.x >= (rect.minX() >> 4) - chunkRadius && pos.x <= ((rect.maxX() - 1) >> 4) + chunkRadius
            && pos.z >= (rect.minZ() >> 4) - chunkRadius && pos.z <= ((rect.maxZ() - 1) >> 4) + chunkRadius;
    }

    /** All layers are uploaded into replacement VAOs before any old layer is retired.
     * The old wall is therefore present until the very frame its neighbor can draw. */
    private final class BoardBucket {
        final BoardLod lod = new BoardLod();
        final Object key;
        final BlockPos anchor;
        final float scale;
        final SequencedSet<Display> members = new LinkedHashSet<>();
        final ByteBufferBuilder memory = new ByteBufferBuilder(32768);
        private Map<RenderType, TerrainMesh.Layer> slots = new IdentityHashMap<>();
        private final Map<Display, MeshBuild.Picture> assembling = new LinkedHashMap<>();
        private CompletableFuture<SurfaceBake.Batch> pending;
        private final Map<RenderType, TerrainMesh.Layer> staging = new IdentityHashMap<>();
        private int pendingPage, row, layerIndex, offset;
        private int page, textureEdge, publishedEdge;
        private Map<Integer,String> liveLayers = Map.of();
        private BoardGeometry geometryInFlight;
        private int waterQuads, waterSides, waterSeams;
        private boolean waterMapped;
        private Map<Long,Integer> edges;
        private boolean dirty, waitingForPreview, refresh = true;
        private int cut, publishedCut;
        private boolean fog, shaderWater;
        private long retry, coalesceUntil;

        BoardBucket(Object key, BlockPos anchor, int width) {
            this.key = key;
            this.anchor = anchor;
            scale = 1.0F / width;
        }

        Vector3f eye(Vec3 camera) {
            return new Vector3f((float)(camera.x - anchor.getX()),
                (float)(camera.y - anchor.getY() - BASE), (float)(camera.z - anchor.getZ()));
        }

        void cancel() {
            if (geometryInFlight != null) geometryInFlight.cancel();
            if (pending != null) pending.cancel(false);
            staging.values().forEach(TerrainMesh.Layer::close);
            staging.clear();
            if (pendingPage != 0) TextureUtil.releaseTextureId(pendingPage);
            pendingPage = row = layerIndex = offset = 0;
            pending = null;
            geometryInFlight = null;
            assembling.clear();
            coalesceUntil = 0;
            dirty = true;
        }

        void remove(Display display) {
            members.remove(display);
            refresh = true;
            cancel();
        }

        void flush(Vec3 camera) {
            var first = members.getFirst();
            int floor = first.tile.floor() - first.area.bottom();
            boolean showFog = MapFrame3D.FOG.get();
            int edge = MapFrame3D.TEXTURE.get();
            boolean water = MapFrame3D.SHADER_WATER.get();
            if (cut != floor || fog != showFog || textureEdge != edge || shaderWater != water) {
                shaderWater = water;
                cut = floor;
                fog = showFog;
                textureEdge = edge;
                refresh = true;
                cancel();
            }
            if (pending != null && pending.isDone()) {
                try {
                    if (!upload(pending.join(), eye(camera))) return;
                    waterQuads = geometryInFlight.waterQuads();
                    waterSides = geometryInFlight.waterSides();
                    waterSeams = geometryInFlight.waterSeams();
                    waterMapped = geometryInFlight.waterMapped();
                    geometryInFlight = null;
                    if (edges != null && RenderMetrics.sink != null) RenderMetrics.sink.publishedEdges(edges);
                    assembling.forEach((display, picture) -> {
                        display.published = picture;
                        display.previews.keySet().removeIf(k -> picture.meshes().containsKey(k.pos().toLong()));
                        display.joined = display.joining;
                        if (picture == display.picture) display.changed.published();
                    });
                    pending = null;
                    assembling.clear();
                } catch (RuntimeException failure) {
                    LOG.warn("Cannot assemble board {}", key, failure);
                    cancel();
                    retry = System.nanoTime() + 1_000_000_000L;
                }
            }
            if (!dirty || pending != null || System.nanoTime() < retry) return;
            // A reversal can discard all staged work. Leave an already current
            // board on the GPU unless membership, settings or seam state changed.
            if (!refresh && members.stream().noneMatch(d -> d.picture != d.published
                    || !d.joined && d.canJoin())) {
                dirty = false;
                return;
            }
            // Existing, fully received members change resolution together.
            // A new tile, stalled stream or failed model never blocks the board.
            if (members.stream().anyMatch(Display::switching) &&
                members.stream().anyMatch(Display::awaitingSwitch)) return;
            // A burst of adjacent completions should produce one replacement.
            // Never wait for a missing packet or hold a completed tile indefinitely.
            if (members.size() > 1 && members.stream().anyMatch(d -> d.build != null)) {
                long now = System.nanoTime();
                if (coalesceUntil == 0) coalesceUntil = now + 100_000_000L;
                if (now < coalesceUntil) return;
            }
            coalesceUntil = 0;
            dirty = false;
            List<BoardGeometry.Tile> tiles = new ArrayList<>();
            // The same complete board at L2 or L1 is also a valid cache entry
            // for a later retreat. Join an intermediate stage only when every
            // member can appear in that stage in this very same GPU swap.
            var stage = first.picture;
            boolean together = stage != null && members.stream().allMatch(d -> d.picture != null &&
                BoardLod.sameStage(stage.level(), stage.volume().grid.step(), d.picture.level(),
                    d.picture.volume().grid.step(), d.picture.meshes().size(), d.area.chunksX() * d.area.chunksZ()));
            for (var display : members) {
                var picture = display.picture;
                if (picture == null) continue;
                var pos = display.tile.getBlockPos();
                assembling.put(display, picture);
                display.joining = together || display.canJoin();
                tiles.add(new BoardGeometry.Tile(pos.getX() - anchor.getX(), pos.getZ() - anchor.getZ(),
                    picture.volume(), picture.meshes().values().stream().flatMap(mesh -> mesh.layers.stream()).toList(),
                    display.joining));
            }
            Set<Integer> sorted = new HashSet<>();
            var layers = RenderType.chunkBufferLayers();
            for (int i = 0; i < layers.size(); i++) if (layers.get(i).sortOnUpload()) sorted.add(i);
            edges = RenderMetrics.sink != null && RenderMetrics.sink.observeEdges() ? new HashMap<>() : null;
            if (tiles.isEmpty()) {
                upload(new SurfaceBake.Batch(List.of(), null, 0, 0), eye(camera));
                waterQuads = waterSides = waterSeams = 0;
                waterMapped = false;
                return;
            }
            var catalog = atlas.catalog(Minecraft.getInstance(), edge);
            var format = LodStore.format(RenderType.solid());
            int entityOffset = WaterMaterial.offset(format);
            int waterOffset = shaderWater ? entityOffset : -1;
            var batch = new BoardGeometry(tiles, cut, sorted, fog, edges, waterOffset);
            geometryInFlight = batch;
            if (shaderWater && waterOffset >= 0 && !waterMapped)
                LOG.info("MF3D_STILL_WATER offset={}", waterOffset);
            var layout = format == null ? null : SurfaceBake.Layout.of(format);
            int solid = layers.indexOf(RenderType.solid()), cutout = layers.indexOf(RenderType.cutout());
            int width = first.area.width();
            // Only vanilla or the inspected Complementary mapping. Unknown shader
            // packs may override alpha tests, UVs or move terrain arbitrarily.
            var coverage = (entityOffset >= 0 || format == DefaultVertexFormat.BLOCK)
                ? new CutoutCoverage(layers.indexOf(RenderType.cutoutMipped()), width, entityOffset) : null;
            pending = CompletableFuture.supplyAsync(() -> {
                var geometry = batch.build();
                batch.checkActive();
                var packing = catalog.packLayers(geometry, layout, coverage, batch::checkActive);
                batch.checkActive();
                var baked = packing.assemble(geometry, surfaces, solid, cutout, width, layout);
                batch.checkActive();
                return baked.prepareUpload(coverage);
            }, assembly);
        }

        private boolean upload(SurfaceBake.Batch batch, Vector3f eye) {
            var sheet = batch.page();
            if (sheet != null && row < sheet.height()) {
                if (pendingPage == 0) pendingPage = TextureUtil.generateTextureId();
                row = FrozenAtlas.pageRows(sheet, pendingPage, row, uploads);
                if (row < sheet.height()) return false;
            }
            var layers = RenderType.chunkBufferLayers();
            while (layerIndex < batch.layers().size()) {
                var data = batch.layers().get(layerIndex);
                var layer = layers.get(data.index());
                int remaining = data.bytes().length - offset;
                int length = uploads.take(remaining, 1);
                if (remaining > 0 && length == 0) return false;
                if (offset == 0) {
                    VertexFormat format = LodStore.format(layer);
                    if (format == null || data.stride() != format.getVertexSize())
                        throw new IllegalStateException("Board format changed before upload");
                    var type = VertexFormat.IndexType.least(data.count());
                    QuadOrder order = data.centers() == null ? null
                        : new QuadOrder(data.centers(), data.starts(), type, eye, scale);
                    if (order != null) order.prepare(preprocess);
                    var water = data.waterDirections() == null ? null : new WaterIndex(data.waterDirections(), preprocess);
                    staging.put(layer, new TerrainMesh.Layer(order, data.ranges(), data.count() / 4, format, water));
                }
                var slot = staging.get(layer);
                if (length > 0) slot.buffer().write(data.bytes(), offset, length, uploads);
                offset += length;
                if (offset < data.bytes().length) return false;
                var initial = slot.initialSort(memory, eye, uploads);
                if (initial == QuadOrder.Initial.WAIT) return false;
                var metrics = RenderMetrics.sink;
                if (metrics != null) {
                    if (initial == QuadOrder.Initial.STREAMED)
                        metrics.streamed(this, slot, layer, data.count(), slot.indexBytes());
                    else metrics.compiled(this, slot, layer, data.count(), slot.indexBytes());
                }
                layerIndex++;
                offset = 0;
            }
            slots.values().forEach(TerrainMesh.Layer::close);
            slots = new IdentityHashMap<>(staging);
            staging.clear();
            if (page != 0) TextureUtil.releaseTextureId(page);
            page = pendingPage;
            publishedCut = cut;
            refresh = false;
            publishedEdge = sheet == null ? 16 : sheet.edge();
            if (!batch.live().isEmpty() && !batch.live().equals(liveLayers))
                LOG.info("MF3D_ATLAS_FALLBACK board={} layers={}", key, batch.live());
            liveLayers = batch.live();
            pendingPage = row = layerIndex = offset = 0;
            if (batch.saved() > 0 && RenderMetrics.sink != null)
                RenderMetrics.sink.surfaces(batch.saved(), batch.strips(), batch.disk());
            LOG.debug("MF3D_BATCH layers={} saved={} strips={}", slots.size(), batch.saved(), batch.strips());
            return true;
        }

        void dispose() {
            cancel();
            slots.values().forEach(TerrainMesh.Layer::close);
            slots.clear();
            if (page != 0) com.mojang.blaze3d.platform.TextureUtil.releaseTextureId(page);
            page = 0;
            memory.close();
        }
    }

    static boolean complete(int expected, int received, int built, int actual, int target, boolean dirty) {
        return expected > 0 && expected == received && received == built && actual == target && !dirty;
    }

    private final class Display {
        final TileEntity tile;
        final Long2ObjectMap<Snapshot> chunks = new Long2ObjectOpenHashMap<>();
        final TileUpdates changed = new TileUpdates();
        private Area area;
        private UUID world;
        private BoardIndex board;
        private BoardBucket bucket;
        private MeshBuild build;
        private final Map<Terrain.Key, TerrainPreview> previews = new HashMap<>();
        private MeshBuild.Picture picture, published;
        private boolean joined, joining;
        private int target = -1, next = 2;
        private int[] steps;
        private long retry;

        Display(TileEntity tile) { this.tile = tile; }

        boolean visible(RenderLevelStageEvent event) {
            return !tile.isRemoved() && area != null && event.getFrustum().isVisible(
                new AABB(tile.getBlockPos()).expandTowards(0, area.height() / (double) area.width(), 0));
        }

        boolean complete() {
            return picture != null && TerrainRenderer.complete(area.chunksX() * area.chunksZ(),
                chunks.size(), picture.meshes().size(), picture.level(), target, changed.size() != 0
                    || picture.volume().grid.step() != steps[target]);
        }

        boolean switching() {
            return published != null && picture != published &&
                (published.level() != picture.level() ||
                    published.volume().grid.step() != picture.volume().grid.step());
        }

        boolean full(MeshBuild.Picture image) {
            return image != null && image.meshes().size() == area.chunksX() * area.chunksZ();
        }

        // A queued live edit doesn't make the current complete geometry partial.
        // Keep joined edges until their replacement is ready to publish.
        boolean canJoin() {
            return picture != null && (picture == published && joined ||
                picture.level() == target && picture.volume().grid.step() == steps[target]
                    && full(picture));
        }

        boolean awaitingSwitch() {
            return published != null && published == picture && System.nanoTime() >= retry
                && full(picture)
                && (picture.level() != target || picture.volume().grid.step() != steps[target]);
        }

        void prepare() {
            if (!tile.area().equals(area) || !tile.world().equals(world)) {
                dispose();
                area = tile.area();
                world = tile.world();
                refreshBoard();
                terrain.replay(this::accept);
                terrain.previews().forEach(this::preview);
                var metrics = RenderMetrics.sink;
                if (metrics != null) metrics.displayReset(this, "replay");
            }
            if (bucket == null) attach();
        }

        void select(int wanted, int[] fresh) {
            if (target != wanted || !Arrays.equals(steps, fresh)) {
                if (picture != published && !BoardLod.usable(published == null ? -1 : published.level(),
                        picture.level(), picture.volume().grid.step(), wanted, fresh)) {
                    if (bucket.assembling.containsKey(this)) bucket.cancel();
                    changed.discard();
                    picture = published;
                }
                // A moving viewer can cross both thresholds before the first
                // preview completes. The same L2 work is usable at all distances.
                boolean keepPreview = build != null && picture == null && next == 2 && steps[2] == fresh[2];
                target = wanted;
                steps = fresh;
                if (!keepPreview) stopBuild();
                next = TileUpdates.firstStage(picture == null ? -1 : picture.level(), wanted, changed.size() != 0);
                // A preview may become final without a new mesh (camera turned back).
                if (canJoin() && (!joined || bucket.assembling.containsKey(this) && !joining))
                    bucket.dirty = true;
            }
        }

        void preview(TerrainPreview preview) {
            var key = preview.key();
            if (area == null || !key.world().equals(world) || !key.dimension().equals(area.dimension())) return;
            int dx = (key.x() << 4) - area.minX(), dz = (key.z() << 4) - area.minZ();
            if (dx > -16 && dz > -16 && dx < area.width() && dz < area.width()
                && !chunks.containsKey(key.pos().toLong())) previews.put(key, preview);
        }

        void accept(Terrain.Key key, Snapshot snapshot) {
            if (area == null || !key.world().equals(world) || !key.dimension().equals(area.dimension())) return;
            int dx = (key.x() << 4) - area.minX(), dz = (key.z() << 4) - area.minZ();
            if (dx <= -16 || dz <= -16 || dx >= area.width() || dz >= area.width()) return;
            long id = key.pos().toLong();
            var previous = chunks.put(id, snapshot);
            if (previous != null && previous.version() == snapshot.version()) return;
            // Only tiles whose own source rectangle overlaps the chunk can change.
            // Open seam faces are masked later, so no cross-map dirty propagation.
            if (previous == null) {
                long now = System.nanoTime();
                changed.arrived(now);
                if (bucket != null) bucket.lod.arrived(now);
            }
            if (previous != null || build != null || picture != null) {
                int radius = seamRadius(Math.max(steps[1], steps[2]));
                for (int x = -radius; x <= radius; x++) for (int z = -radius; z <= radius; z++) {
                    long near = ChunkPos.asLong(key.x() + x, key.z() + z);
                    if (chunks.containsKey(near)) changed.add(near);
                }
            }
            var metrics = RenderMetrics.sink;
            if (metrics != null) metrics.accepted(id, changed.size());
        }

        void advance(ClientLevel client, long deadline) {
            if (picture != published || complete() || System.nanoTime() < retry) return;
            int expected = area.chunksX() * area.chunksZ();
            int built = picture == null ? 0 : picture.meshes().size();
            if (build == null) {
                if (!changed.canStart(expected, chunks.size(), built, System.nanoTime())) return;
                if (built < expected) next = 2;
                else if (bucket.waitingForPreview && picture.level() == 2 && next == 1) return;
            }
            try {
                boolean publish = built < expected || TileUpdates.publish(picture.level(), target, next);
                if (build == null) {
                    if (atlasLayout == null) {
                        atlasLayout = AtlasLayout.capture(Minecraft.getInstance(), preprocess)
                            .exceptionally(failure -> {
                                LOG.warn("Cannot fingerprint atlas, isolating this reload's meshes", failure);
                                return ThreadLocalRandom.current().nextLong();
                            });
                    }
                    if (!atlasLayout.isDone()) return;
                    boolean partial = picture != null && picture.level() == target && changed.size() != 0
                        && picture.volume().grid.step() == steps[target];
                    var dirty = changed.begin(chunks.keySet(), partial, publish);
                    build = new MeshBuild(lods, preprocess, world, area, next, steps[next], chunks, dirty,
                        partial && next == target ? picture : null, atlasLayout.resultNow());
                }
                if (!build.advance(client, deadline)) return;
                var ready = build.picture();
                if (publish) changed.stage();
                else changed.committed();
                stopBuild();
                // A local update warms its coarse stages without replacing the rest of
                // a finished tile with a mix of different lattices.
                if (publish) {
                    picture = ready;
                    bucket.dirty = true;
                }
                next = next == target ? 2 : next - 1;
            } catch (RuntimeException failure) {
                stopBuild();
                retry = System.nanoTime() + 1_000_000_000L;
                LOG.warn("Cannot prepare map {} at LOD{}", area, next, failure);
            }
        }

        void refreshBoard() {
            if (area == null || tile.world() == null) return;
            board = new BoardIndex(tile.getBlockPos().asLong(), area, terrain.boards());
            if (bucket != null && !bucketKey(this).equals(bucket.key)) {
                bucket.remove(this);
                bucket = null;
            }
            if (bucket == null) attach();
        }

        private void attach() {
            var owner = bucketFor(this);
            owner.members.add(this);
            if (picture != null) {
                owner.refresh = true;
                owner.cancel();
            }
        }

        private void stopBuild() {
            changed.abort();
            if (build != null) build.close();
            build = null;
        }

        void invalidate() {
            stopBuild();
            if (bucket != null) bucket.remove(this);
            bucket = null;
            picture = published = null;
            joined = false;
            changed.clear();
            next = 2;
        }

        void dispose() {
            invalidate();
            chunks.clear();
            previews.clear();
            area = null;
            world = null;
        }
    }
}
