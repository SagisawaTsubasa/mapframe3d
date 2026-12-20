package dev.mapframe3d;

import dev.mapframe3d.client.ClientEvents;
import net.neoforged.api.distmarker.Dist;
import net.minecraft.core.registries.Registries;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.registries.*;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.config.ModConfig;
import net.neoforged.neoforge.common.ModConfigSpec;

@Mod(MapFrame3D.ID)
public final class MapFrame3D {
    public static final String ID = "mapframe3d";
    private static final ModConfigSpec.Builder SERVER = new ModConfigSpec.Builder();
    public static final ModConfigSpec.EnumValue<TerrainPreview.Mode> PREVIEW = SERVER
        .comment("First push for new viewers. AUTO selects LOD3 for 2-3 viewers, LOD4 for 4+.")
        .defineEnum("previewLevel", TerrainPreview.Mode.AUTO);
    public static final ModConfigSpec.IntValue STEP = SERVER.comment("World layers per scroll notch.")
        .defineInRange("scrollStep", 4, 1, 256);
    private static final ModConfigSpec.Builder CLIENT = new ModConfigSpec.Builder();
    public static final ModConfigSpec.BooleanValue CLEAN = CLIENT.comment("Delete snapshots unused for seven days.")
        .define("cleanColdSnapshots", true);
    public static final ModConfigSpec.BooleanValue FOG = CLIENT.define("showFog", true);
    public static final ModConfigSpec.DoubleValue POINTER_MULTIPLIER = CLIENT
        .comment("Multiply the distance-based magnification of the pointer window.")
        .defineInRange("pointerMultiplier", 1.0, 0.5, 4.0);
    public static final ModConfigSpec.BooleanValue POINTER_OPTICAL = CLIENT
        .comment("Redraw the targeted board in the magnifier. Disable to magnify screen pixels only.")
        .define("pointerOptical", true);
    public static final ModConfigSpec.IntValue POINTER_CORNER = CLIENT
        .comment("Pointer window corner, clockwise from top left. Shift + pointer key cycles corners.")
        .defineInRange("pointerCorner", 0, 0, 3);
    public static final ModConfigSpec.BooleanValue SHADER_WATER = CLIENT
        .comment("Use static water surfaces with supported Complementary shader packs.")
        .define("shaderWater", false);
    public static final ModConfigSpec.IntValue DISTANCE = CLIENT.comment("Distance to LOD2 in blocks. LOD1 starts at half.")
        .defineInRange("lod.distance2", 10, 1, 512);
    public static final ModConfigSpec.ConfigValue<Integer> TEXTURE = CLIENT.comment("Texels per 16px block edge (4, 8, 16).")
        .define("textureEdge", 8, TextureEdge::valid);

    static final class TextureEdge {
        static boolean valid(Object value) {
            return value instanceof Integer n && (n == 4 || n == 8 || n == 16);
        }
    }
    public static final ModConfigSpec.IntValue BASE = CLIENT.comment("Sampling multiplier for LOD1 and LOD2. LOD0 stays at 1.")
        .defineInRange("baseSample", 1, 1, 8);
    public static final ModConfigSpec.IntValue L1 = CLIENT.comment("Cubic merge factors relative to base sampling.")
        .defineInRange("lod.level1", 2, 1, 8);
    public static final ModConfigSpec.IntValue L2 = CLIENT.defineInRange("lod.level2", 3, 1, 8);

    private static final DeferredRegister.Blocks BLOCKS = DeferredRegister.createBlocks(ID);
    private static final DeferredRegister.Items ITEMS = DeferredRegister.createItems(ID);
    public static final DeferredItem<net.minecraft.world.item.Item> POINTER =
        ITEMS.registerSimpleItem("pointer", new net.minecraft.world.item.Item.Properties().stacksTo(1));
    private static final DeferredRegister<BlockEntityType<?>> TYPES = DeferredRegister.create(Registries.BLOCK_ENTITY_TYPE, ID);
    static final DeferredBlock<TileBlock> TILE = BLOCKS.registerBlock("tile", TileBlock::new);
    static final DeferredHolder<BlockEntityType<?>, BlockEntityType<TileEntity>> TILE_ENTITY =
        TYPES.register("tile", () -> BlockEntityType.Builder.of(TileEntity::new, TILE.get()).build(null));

    public MapFrame3D(IEventBus bus, ModContainer container, Dist dist) {
        bus.addListener(Scroll::register);
        bus.addListener(Pan::register);
        bus.addListener((net.neoforged.neoforge.event.BuildCreativeModeTabContentsEvent event) -> {
            if (event.getTabKey() == net.minecraft.world.item.CreativeModeTabs.TOOLS_AND_UTILITIES)
                event.accept(POINTER.get());
        });
        bus.addListener(Terrain::register);
        bus.addListener(TerrainPreview::register);
        bus.addListener(BoardMembers::register);
        NeoForge.EVENT_BUS.addListener((net.neoforged.neoforge.event.tick.ServerTickEvent.Post event) -> {
            for (var level : event.getServer().getAllLevels()) {
                Boards boards = Boards.get(level);
                boards.push.tick(level, boards);
            }
        });
        if (dist == Dist.CLIENT) ClientEvents.register(bus);
        BLOCKS.register(bus);
        ITEMS.register(bus);
        TYPES.register(bus);
        NeoForge.EVENT_BUS.addListener(TileBlock::interact);
        container.registerConfig(ModConfig.Type.SERVER, SERVER.build());
        container.registerConfig(ModConfig.Type.CLIENT, CLIENT.build());
    }
}
