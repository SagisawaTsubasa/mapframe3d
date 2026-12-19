# MapFrame3D

**中文：** [README.md](README.md)

MapFrame3D turns filled maps placed on the ground into one-block-wide miniature 3D terrain for Minecraft 1.21.1 (NeoForge). Adjacent maps join into a single sand table, so a whole landscape fits on your floor.

- Minecraft 1.21.1 / NeoForge 21.1.x / Java 21
- One JAR for both client and server (singleplayer only needs the client)
- Works with Iris and shader packs

## Features

- **Miniature terrain**: each map occupies one block and shows its region as 3D terrain. Block entities are drawn separately at the finest level.
- **Multi-map sand tables**: lay maps edge to edge at the same height and they form one board. Seam faces are culled and transparent faces are sorted across the whole board.
- **Layer scrolling**: aim at a board and press Ctrl+Scroll to raise or lower the displayed bottom layer.
- **Panning**: aim at a board and press Ctrl+Arrow keys to shift the displayed region by one map in the direction you face. All connected maps move together.
- **Sand table pointer**: right-click terrain inside a board to print its original dimension and coordinates in chat. Press V to toggle the magnify-and-highlight window.
- **Comparator output**: a redstone comparator next to any tile reads the collection progress of the whole board (0–15).
- **Three levels of detail**: nearby boards are drawn in full detail, distant ones switch to coarser levels. Each level is cached on disk, so switching back does not rebuild it.
- **Server push**: the server only sends chunk data for boards a player is looking at. Reading remote terrain does not generate chunks.
- **Runtime export**: run `/mf3d_export` to write recent render counters, frame times and the current scene to a JSON file.

## Installation

1. Install NeoForge 21.1.262 or any later 21.1.x build.
2. Drop `mapframe3d-<version>.jar` into your `mods` folder.
3. On a dedicated server, install the same JAR on the server as well.

Optional: Iris with a shader pack. Boards render correctly under shaders; with Complementary-based packs you can enable the static water material (`shaderWater` below).

## Usage

### Placing and extending

- Right-click the sturdy top face of a block with a filled map. The map turns into a sand table tile in place. An empty map is filled with your current position.
- Placing a filled map right next to an existing tile is refused, as is a gap between two separate boards.
- Break the tile or remove its support block to get the original map back.

### Scrolling and panning

- Aim at a board and press **Ctrl+Scroll**: scroll up to lower the displayed bottom of the board, scroll down to raise it. Default is 4 layers per notch.
- Aim at a board and press **Ctrl+Arrow keys**: up, right, down and left map to forward, right, backward and left relative to where you are looking. Each press shifts the view by one map; the maps themselves stay put.

### Sand table pointer

- Craft it from one redstone dust, one copper ingot and one amethyst shard (shapeless).
- Right-click terrain inside a board to print the source dimension and the original block coordinates in chat.
- Press **V** to toggle the magnify-and-highlight window: a separate window shows a magnified view and outlines the block you are pointing at. Magnification adapts to distance and can be scaled with `pointerMultiplier`.

### Comparator

Attach a redstone comparator to any tile of a board to read its progress. The server averages the collected chunk ratio over all maps and converts it to 0–15. Chunks confirmed as ungenerated count as handled.

## Configuration

The client config lives in `config/mapframe3d-client.toml`, the server config in the world's `serverconfig/mapframe3d.toml`. NeoForge reloads the files, so no restart is needed.

| Option | Side | Default | Effect |
|---|---|---|---|
| `scrollStep` | server | 4 | World layers per scroll notch |
| `previewLevel` | server | AUTO | Which coarse level new viewers receive first. AUTO picks by the number of simultaneous viewers |
| `cleanColdSnapshots` | client | true | Delete disk snapshots unused for seven days |
| `showFog` | client | true | Show ungenerated chunks as fog faces |
| `pointerMultiplier` | client | 1.0 | Multiplier for the pointer window magnification (0.5–4.0) |
| `shaderWater` | client | false | With Complementary-based shader packs, use the shader's static water material for board water |
| `textureEdge` | client | 8 | Texels per 16-pixel block edge: 4, 8 or 16. Lower saves texture space |
| `lod.distance2` | client | 10 | Distance in blocks at which the coarsest level is used. The middle level starts at half that distance |
| `baseSample` | client | 1 | Sampling step multiplier for the two coarser levels |
| `lod.level1`, `lod.level2` | client | 2, 3 | Merge factors of the two coarser levels |

## How it works

The server pushes chunk data to observers. The client builds the coarsest level first, shows it, then refines toward the level matching the viewing distance. Compiled meshes are written to `mapframe3d/lod/v1/` in the game directory and read back from disk while their content and format still match. When the level changes, the old picture stays until the new one is ready, then the whole board is replaced at once.

Per-frame vertex uploads for all boards are capped, so refining a large board is spread over several frames.

## Known issues

- While panning with Ctrl+Arrow keys, the whole board disappears briefly before the shifted view is ready.
- The pointer magnify window does not show up under some shader setups.
- Some launchers do not show this mod's icon in their mod list.
- Water and leaves inside a board are static and do not sway with shaders.

## Development

```powershell
.\gradlew.bat build      # build and run tests; output in build/libs
.\gradlew.bat test       # tests only
.\gradlew.bat runClient  # launch a development client
.\gradlew.bat runServer  # launch a development server
```

`src/smoke` holds development-only automated probes. They load only when launched with `-Psmoke=<mode>` and are not packaged in the release JAR. The probes rely on test worlds prepared locally, which are not part of the repository.

## License

This project is licensed under the [MIT License](LICENSE).

MapFrame3D is an unofficial Minecraft mod, not affiliated with Mojang Studios or Microsoft.
