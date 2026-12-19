package dev.mapframe3d;

import com.mojang.logging.LogUtils;
import java.util.*;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.gui.screens.TitleScreen;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.common.NeoForge;

@Mod(value = MapFrame3D.ID, dist = Dist.CLIENT)
public final class ClientSmoke {
    private int ticks;

    private final Map<Long, Long> versions = new TreeMap<>();
    private final Set<Long> fog = new HashSet<>();
    private int visible, updates, settled;
    private int scrollStage;
    private boolean sawAir, sawGold;
    private volatile boolean captured;

    public ClientSmoke() {
        if (Boolean.getBoolean("mapframe3d.boardProbe")) {
            new BoardProbe();
        } else if (System.getProperty("mapframe3d.renderProbe") != null) {
            new RenderProbe();
        } else if (PerfProbe.enabled()) {
            new PerfProbe();
        } else if (LodProbe.enabled()) {
            new LodProbe();
        } else if (WorldProbe.enabled()) {
            NeoForge.EVENT_BUS.addListener(this::arrival);
            NeoForge.EVENT_BUS.addListener(this::tile);
            NeoForge.EVENT_BUS.addListener(this::observe);
        } else NeoForge.EVENT_BUS.addListener(this::tick);
    }

    private void tile(TileEntity.Visible event) { visible++; }

    private void arrival(Terrain.Arrival event) {
        Terrain frame = event.frame;
        if (!frame.fog() && frame.key().x() == 0 && frame.key().z() == 1) inspectMarker(frame);
        long key = frame.key().pos().toLong();
        if (versions.put(key, frame.version()) != null) updates++;
        if (frame.fog()) fog.add(key);
        else fog.remove(key);
    }

    // Both viewers must see the same deliberate transition, including on a previously saved world.
    private void inspectMarker(Terrain frame) {
        var buf = new net.minecraft.network.FriendlyByteBuf(io.netty.buffer.Unpooled.wrappedBuffer(frame.data()));
        try {
            int y = 1 - buf.readInt();
            buf.readInt();
            var biomes = Minecraft.getInstance().level.registryAccess()
                .registryOrThrow(net.minecraft.core.registries.Registries.BIOME);
            for (int i = buf.readVarInt(); i != 0; i = buf.readVarInt()) {
                var section = new net.minecraft.world.level.chunk.LevelChunkSection(biomes);
                section.read(buf);
                if (i - 1 != y >> 4) continue;
                var state = section.getBlockState(15, y & 15, 6);
                if (state.isAir()) sawAir = true;
                if (sawAir && state.is(net.minecraft.world.level.block.Blocks.GOLD_BLOCK)) sawGold = true;
                LogUtils.getLogger().info("MF3D_MARKER air={} gold={} at (15,1,22)", sawAir, sawGold);
                return;
            }
            sawAir = true; // Entire section is air and was omitted from the palette stream.
        } finally { buf.release(); }
    }

    private void observe(ClientTickEvent.Post event) {
        Minecraft mc = Minecraft.getInstance();
        if (!mc.isGameLoadFinished()) return;
        if (++ticks % 200 == 0)
            LogUtils.getLogger().info("MF3D_RECEIVED tiles={} keys={} fog={} updates={}", visible, versions.size(), fog.size(), updates);
        if (ticks > 3600) throw new AssertionError("Timed out waiting for the full map");
        if (mc.level == null || mc.player == null) return;
        mc.options.hideGui = true;
        if (mc.hasSingleplayerServer() && visible >= 25 && versions.size() >= 200 && scrollStage < 3) {
            var near = new net.minecraft.core.BlockPos(7, 6, 6);
            var far = new net.minecraft.core.BlockPos(9, 6, 10);
            if (mc.level.getBlockEntity(far) instanceof TileEntity tile && tile.area() != null) {
                if (scrollStage == 0) {
                    net.neoforged.neoforge.network.PacketDistributor.sendToServer(new Scroll(near, false));
                    scrollStage++;
                } else if (scrollStage == 1 && tile.floor() == tile.area().bottom() + 4) {
                    net.neoforged.neoforge.network.PacketDistributor.sendToServer(new Scroll(near, true));
                    scrollStage++;
                } else if (scrollStage == 2 && tile.floor() == tile.area().bottom()) {
                    LogUtils.getLogger().info("MF3D_SCROLL shared floor updated and restored across 5x5");
                    scrollStage++;
                }
            }
            return;
        }
        if (visible < 25 || versions.size() != 1600 || fog.size() == 1600 || updates == 0 || !sawGold) return;
        if (++settled == 160) {
            LogUtils.getLogger().info("MF3D_VIEW tiles={} chunks={} fog={} updates={} digest={}",
                visible, versions.size(), fog.size(), updates,
                com.google.common.hash.Hashing.sha256().hashUnencodedChars(versions.toString()));
            Screenshot.grab(mc.gameDirectory, mc.getMainRenderTarget(), message -> captured = true);
        }
        if (captured && settled > 190) {
            mc.level.disconnect();
            mc.disconnect();
            mc.stop();
        }
    }

    private void tick(ClientTickEvent.Post event) {
        Minecraft mc = Minecraft.getInstance();
        if (!mc.isGameLoadFinished() || mc.getOverlay() != null) return;
        if (!(mc.screen instanceof TitleScreen)) {
            if (++ticks > 400) throw new AssertionError("Expected title screen, got " + mc.screen);
            return;
        }
        if (++ticks < 30) return;
        if (mc.getBlockRenderer().getBlockModel(MapFrame3D.TILE.get().defaultBlockState()) == mc.getModelManager().getMissingModel())
            throw new AssertionError("Map tile model is missing");
        LogUtils.getLogger().info("MF3D_CLIENT_READY title screen, resource reload and tile model OK");
        mc.stop();
    }
}
