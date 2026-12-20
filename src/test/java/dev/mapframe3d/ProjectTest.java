package dev.mapframe3d;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ProjectTest {
    @Test void packagedNeoForgeLogoIsUniqueSquareAndVisible() throws IOException {
        try (var jar = new java.util.zip.ZipFile(System.getProperty("mapframe3d.archive"))) {
            var entry = jar.getEntry("META-INF/neoforge.mods.toml");
            assertNotNull(entry);
            String metadata;
            try (var stream = jar.getInputStream(entry)) {
                metadata = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
            }
            String mod = metadata.split("\\[\\[mods]]", 2)[1].split("\\[\\[", 2)[0];
            assertTrue(mod.contains("modId=\"mapframe3d\""));
            assertTrue(mod.contains("version=\"" + System.getProperty("mapframe3d.version") + "\""));
            String logo = "mapframe3d.png";
            assertTrue(mod.contains("logoFile=\"" + logo + "\""));
            assertEquals(1, jar.stream().filter(e -> e.getName().equalsIgnoreCase(logo)).count());
            var icon = jar.getEntry(logo);
            assertNotNull(icon);
            try (var stream = jar.getInputStream(icon)) {
                var image = javax.imageio.ImageIO.read(stream);
                assertNotNull(image);
                assertEquals(128, image.getWidth());
                assertEquals(128, image.getHeight());
                assertTrue(java.util.Arrays.stream(image.getRGB(0,0,128,128,null,0,128))
                    .anyMatch(pixel -> (pixel >>> 24) != 0));
            }
        }
    }

    @Test void oldConfigsCanOmitTextureEdge() {
        assertFalse(MapFrame3D.TextureEdge.valid(null));
        assertFalse(MapFrame3D.TextureEdge.valid("8"));
        assertFalse(MapFrame3D.TextureEdge.valid(12));
        for (int n : new int[]{4, 8, 16}) assertTrue(MapFrame3D.TextureEdge.valid(n));
    }

    private String resource(String path) throws IOException {
        try (var input = getClass().getResourceAsStream("/" + path)) {
            assertNotNull(input, path);
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test void targetsBothSides() throws IOException {
        String meta = resource("META-INF/neoforge.mods.toml");
        assertTrue(meta.contains("21.1.262"));
        assertTrue(meta.contains("side=\"BOTH\""));
    }

    @Test void logoAndPointerAssetsShipAtTheRegisteredPaths() throws IOException {
        assertTrue(resource("META-INF/neoforge.mods.toml").contains("logoFile=\"mapframe3d.png\""));
        assertTrue(resource("assets/mapframe3d/models/item/pointer.json").contains("mapframe3d:item/pointer"));
        assertTrue(resource("data/mapframe3d/recipe/pointer.json").contains("mapframe3d:pointer"));
        for (String path : new String[]{"mapframe3d.png","assets/mapframe3d/textures/item/pointer.png"}) {
            try (var in = getClass().getResourceAsStream("/"+path)) {
                assertNotNull(in);
                var image = javax.imageio.ImageIO.read(in);
                assertEquals(path.startsWith("assets") ? 16 : 128,image.getWidth());
                assertEquals(image.getWidth(), image.getHeight());
            }
        }
        for (String lang : new String[]{"en_us","zh_cn"}) {
            String text = resource("assets/mapframe3d/lang/"+lang+".json");
            assertTrue(text.contains("item.mapframe3d.pointer"));
            assertTrue(text.contains("mapframe3d.pointer.hit"));
            for (var suffix : java.util.List.of("height","horizontal","center","hint","confirm"))
                assertTrue(text.contains("mapframe3d.controls." + suffix));
            assertFalse(text.contains("key.mapframe3d.center"));
            assertFalse(text.contains("mapframe3d.controls.sideways"));
            assertTrue(text.contains("Ctrl+"));
        }
    }

    @Test void tileIsLocalized() throws IOException {
        for (String lang : new String[]{"en_us", "zh_cn"})
            assertTrue(resource("assets/mapframe3d/lang/" + lang + ".json").contains("block.mapframe3d.tile"));
    }
}
