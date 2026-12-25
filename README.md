# open-crafter

open-crafter is a three-part embodied AI platform for **Minecraft 26.3**:

1. **Java Mod (`src/main`, `open-crafter-<ver>.jar`)** — In-game sensors (`vision`, `status`, `interaction`), executors (`input`, `inventory`), visual tweaks (`Hand View`, `Gaze`, `Contact Effects`, `Inventory View`, `Custom FOV`, `Full Bright`, `Hide Crosshair`), and a low-latency local control + shared-memory frame interface. Shipped to end users with zero encoder code or dependencies.
2. **Recording Encoder (`src/encoder`, `open-crafter-encoder-<ver>.jar`)** — High-performance headless encoding engine that replays `.mcrec` packet recordings using user-provided Minecraft profiles and configurable preprocessing/filtering/labeling, writing compressed episodes to disk or streaming raw frames over local sockets. Never bundled in the gameplay mod jar.
3. **Python Package (`python/opencrafter`, PyPI `opencrafter`)** — Synced 1:1 with the mod version. Used by ML researchers to read live sensors, command offline encoding/filtering/labeling (`encode_recordings`, `opencrafter` CLI), read episodes (`Episode`, `EncodedDataset`), or stream rendered packet data directly into PyTorch, TensorFlow, JAX/NumPy, and HuggingFace dataloaders (`PacketDataset`).

Local live-mod interface:
- **Control channel**: Unix domain socket (loopback TCP with a token on Windows), MessagePack messages (requests, fire-and-forget, batches, events).
- **Frame channel**: shared-memory ring (`/dev/shm/open-crafter-<instance>` where `<instance>` is `<pid>-<6 hex>` on Linux outside Flatpak, or `<discovery dir>/<instance>.ring` inside Flatpak / macOS / Windows), zero-copy numpy views.

Works on both OpenGL and Vulkan backends, with or without Iris shader packs. The game's main thread never blocks on the backend.

## Sensors

| Sensor | What |
|---|---|
| Vision | `rgb`: the final presented image (HUD and menus included) · `optical_flow`: ground-truth forward optical flow · `scene_flow`: ground-truth 3D motion · `depth`: planar depth (`inf` = sky, 0 = HUD) · `flow_occluded`: visibility flag. Any combination per frame. Push rate: fixed Hz (default 20 Hz), per client tick, or every frame. |
| Status | Window resolution, dimension and position, yaw/pitch, health, hunger, air bubbles, status effects (level and time) |
| Interaction | Ground-truth events (`interaction`, `interaction.outcome`) and per-frame meta `interactions` for every in-world player action (target, contact point, aim, confirmed world outcome) |

## Ops & Executors

| Area | What |
|---|---|
| Core (`ops.list`, `sensors.list`, `sensor.read`) | Live op discovery and generic sensor registry queries (Python: `c.ops_list()`, `c.sensors`) |
| `input.*` | Relative rotation; attack/use; hotbar; **any key mapping by id** (honors the user's bindings, hold-by-lease semantics); raw screen keys (Esc, Enter, …); unicode typing |
| `inventory.*` | Every vanilla container interaction: all click types, drag, creative, trades, beacon, recipe book, menu buttons, anvil rename, bundles |

## Quick start (backend)

Put the mod jar from [Releases](https://github.com/Kelvinlby/open-crafter/releases) into your
`mods/` folder (with [Fabric API](https://modrinth.com/mod/fabric-api)), and install the Python
client from [PyPI](https://pypi.org/project/opencrafter/):

```bash
pip install opencrafter
```

```python
from opencrafter import Client

with Client() as c:                      # finds the running game by itself
    c.vision.configure(streams=["rgb", "optical_flow", "flow_occluded"], rate_mode="fixed_hz", fixed_hz=20)
    frames = c.frames()
    while True:
        f = frames.wait_next(timeout=1)  # f["rgb"] (H,W,4) u8, f["optical_flow"] (H,W,2) f32, f["flow_occluded"] (H,W,1) u8
        st = c.status.read()
        c.input.hold(["forward", "sprint"])   # stream every step; released if not re-asserted
        c.input.rotate(yaw=2.0)
```

`Client()` pairs with the game automatically on Linux (also Flatpak launchers such as Prism
from Flathub), macOS and Windows: the game writes a small discovery file that the client looks
for. `opencrafter games` (or `python -m opencrafter`) lists running games; the `opencrafter` CLI
also provides `devices`, `filter`, `label`, `encode`, and `flowviz`. To configure it by hand, use
the Connection tab of the settings screen in game, or `Client("unix:/path.sock")`, `Client("tcp:127.0.0.1:port",
token=...)`, `OPENCRAFTER_ENDPOINT` / `OPENCRAFTER_TOKEN` / `OPENCRAFTER_INSTANCE` in Python
([details](docs/PROTOCOL.md#11-finding-the-game-discovery)).

## Settings

`/opencrafter` (or Mod Menu's configure button) opens the settings screen, built with
[YetAnotherConfigLib](https://modrinth.com/mod/yacl), which ships inside the jar (a newer
standalone copy wins). Tabs: **Hand View**, **Camera** (Gaze, custom FOV,
full bright, crosshair), **Effects** (Contact Effects, Inventory View) and **Connection** (transport channel and token, vision push
rate, input hold limits, status). Everything is
persisted in `config/open-crafter.json`.

**Hand View** (off until its *Enabled* toggle is on; purely visual) ports Singularity's Hand View
module and adds per-action swing animations. It animates every in-world action of the local
player, whoever sent it (keyboard, backend, another mod; see [interaction events](docs/ops/interaction.md)):
attacks, stabs and breaks play the left click animation (mining keeps swinging while the break
runs), using an entity, a block or an item plays the right click one once it is confirmed (the
sender swung, or the world changed), and placed blocks fly from the hand also when another mod
placed them. An action off the crosshair turns the hand toward its contact point while it plays.
A swing no action asked for (a mod swinging on its own, a click into the air) plays a short
neutral swing, so it never looks like an action.

- General: server rotations (hands follow the rotation last sent to the server, read from the
  outgoing movement packets), no rotation delay, hide empty hand, skip swapping animation,
  **Remove Skin** (`handView.removeSkin`, default `false`: bare arms use the slim default Alex skin
  instead of the player's own)
- Swing Animation: *Left Click* (Vanilla / **Stub**: a short jab to 3–5 % of the swing that
  trembles while held), *Right Click* (Vanilla / **Smooth**: food slides from the hand to the
  middle and eases back when you stop, a copy of a 3D block item flies from the hand and turns
  into the placed block (its place, size, shape and facing; one flight per placement, so fast
  placing has several in the air), which is drawn once it arrives; the flight is drawn with the
  world, so shader packs shade it, and it leaves the hand in front of everything (even with the
  hand against a wall) and is hidden by nearer blocks once it is out in the open, while a flat one (torch, rail,
  flower) swings to 5 % and back, using an entity or block
  shakes the hand until released), old animations, swing hand, swing duration
- Main Hand / Off Hand / Arm: scale, position and rotation per axis
- Eating: disable, offset, scale, bob

It uses only chaining injectors, so it runs alongside Singularity (both hand views then stack).

**Inventory View** (purely visual) animates inventory screens. *Backpack Open Animation* (off by
default): the player inventory, opened with the inventory key, flies in from the bottom of the
screen and back down when closed, with configurable fly-in and fly-out durations (ticks). The dim
backdrop stays in place and fades; the game takes input again as soon as the screen closes.
*Hide Tooltips* (off by default): inventory screens draw no tooltip at all, not for items, the
recipe book, creative tabs or buttons.

**Gaze** (off by default; render-only) turns the rendered camera toward where the body acts:
server-side rotations and actions off the crosshair. See [gaze](docs/ops/gaze.md).

**Contact Effects** (purely visual) show each action's consequence at its contact point: break
cracks, broken blocks shrinking into the item they dropped, doors, trapdoors, fence gates, levers
and buttons swinging into their new state, hit entities pushed back. See [contact effects](docs/ops/contact-effects.md).

**Render** (purely visual) ports Singularity's Custom FOV and Full Bright modules, both off by
default. *Custom FOV* draws the world with a fixed field of view (1–179°) instead of the game's
own (which sprinting, effects and water change); *Hand Fix* (on by default) keeps vanilla's field
of view for hands, held items and the fire overlay. *Full Bright* has a mode per dimension:
*Gamma* draws every light level as full light (the lightmap is cleared to white; with a shader
pack, which ignores the lightmap, it raises block light to full instead), *Potion* keeps a
client-side Night Vision effect on the player (left out of the status sensor; a Night Vision from
the server is never touched), *Luminance* raises block or sky light to a minimum level for blocks
and entities (chunks are rebuilt when it changes; vanilla's and Sodium's meshers).

*Hide Crosshair* (Camera tab, off by default) never draws the crosshair, its attack indicator or
the debug screen's 3D crosshair, so none of them is in RGB frames or flow. Aiming is unchanged.

Custom FOV and Full Bright run alongside Singularity's modules of the same name. Open Crafter's FOV is applied first, so
Singularity's Custom FOV and Zoom still come on top of it; both Full Brights stack (the brighter
wins), and Open Crafter only renews or removes the Night Vision effect it added itself.

## Documentation

- [Architecture](docs/ARCHITECTURE.md): layers, threading, flow semantics
- [Protocol](docs/PROTOCOL.md): wire format and shared-memory layout
- [Python package](python/README.md): live client, offline encoder commander, episodes, and ML dataloaders
- Ops: [core](docs/ops/core.md) · [vision](docs/ops/vision.md) · [status](docs/ops/status.md) · [input](docs/ops/input.md) · [inventory](docs/ops/inventory.md) · [interaction events](docs/ops/interaction.md)
- Visuals: [gaze](docs/ops/gaze.md) · [contact effects](docs/ops/contact-effects.md)
- [Recording encoder](docs/encoder.md): headless packet-recording encoding engine (`opencrafter.replay` / `opencrafter encode` / `./gradlew encode`), configurable quality filter, gameplay labeler, in-place clip cutter (`opencrafter cut` / `./gradlew cutRecordings`), and on-the-fly streaming dataloaders

## Build

```bash
./gradlew build          # Gameplay mod jar + mod unit tests + encoder unit tests
./gradlew encoderJar     # Standalone open-crafter-encoder-<ver>.jar (never bundled in mod jar)
```

Jars land in `build/libs/`. Requires Java 25. For the Python package from source:
`pip install -e "python[episodes,flowviz]"` (all optional extras: `episodes`, `flowviz`, `torch`,
`tensorflow`, `hf`, `dev`).

## Release

Run the **publish** workflow (Actions → publish → Run workflow) and enter a version without "v"
(e.g. `0.2.0`). It builds the mod jar, standalone encoder jar, and Python package under that
same version (even when one side has no code change, keeping versions strictly in sync), publishes
`opencrafter` to PyPI, and creates the GitHub release `v<version>` with the jars and changelog.

## License

This project is licensed under the [GNU General Public License v3.0 or later](LICENSE).
