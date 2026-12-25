# open-crafter architecture

open-crafter is structured into **three cleanly separated parts** released in lockstep under one version:

| Part | Location / Artifact | Role |
|---|---|---|
| **1. Java Mod** | `src/main` (`open-crafter-<ver>.jar`) | In-game sensors, visual tweaks, and local control/frame transport interface. Shipped to end users; zero encoder code or dependencies. |
| **2. Recording Encoder** | `src/encoder` (`open-crafter-encoder-<ver>.jar`) | Standalone headless packet-replay and rendering engine that produces sensor data on disk or streams raw frames directly into dataloaders. Uses the mod only through `mod.kelvinlby.opencrafter.api.*` and Fabric extension entrypoints. |
| **3. Python Package** | `python/opencrafter` (`opencrafter` on PyPI) | Researcher-facing client and **sole official commander** for the encoder: reads live sensors, commands offline encoding/filtering/labeling, reads `.ocs`/episode datasets, and streams into PyTorch / TensorFlow / JAX / HuggingFace dataloaders. |

---

## 1. Java Mod Layers (`src/main`)

Lower layers never import higher ones. Every rule below is enforced automatically by `ArchitectureTest` in `./gradlew test`.

| Layer | Package | May depend on |
|---|---|---|
| Contracts | `mod.kelvinlby.opencrafter.api` | JDK, SLF4J, JSpecify, `core.config.ConfigStore` |
| Core | `mod.kelvinlby.opencrafter.core` (`core.config`, `core.config.handview`, `core.math`) | JDK, Gson, SLF4J |
| Transport | `mod.kelvinlby.opencrafter.transport` | `api`, `core`, Gson, SLF4J (zero Minecraft/Fabric/LWJGL classes) |
| Game integration | `mod.kelvinlby.opencrafter.client.*` | everything above + Minecraft/Fabric (plus Fabric `*Accessor`/`*Invoker` interfaces) |
| Mixins | `mod.kelvinlby.opencrafter.mixin.<area>` | thin hooks, delegate to `client.*` |

All gameplay code is client-only (`client` entrypoint); the `main` entrypoint does nothing,
so the jar also loads on dedicated servers. Dev-only debug harnesses (`client.vision.debug`,
`client.interaction.debug`) are strictly gated on `FabricLoader.isDevelopmentEnvironment()`.

Feature areas are `ModModule`s, installed by `client.OpenCrafterClient` with a `ModContext`:

| Module | Package | Mixin config |
|---|---|---|
| Transport | `transport` | – |
| Core ops (`ops.list`, `sensors.list`, `sensor.read`) | `client.CoreOpsModule` | – |
| Vision (RGB, optical and scene flow, depth) | `client.vision` (`model` leaf, `capture`, `flow`, `gpu`, `gui`, `hud`, `rate`, `record`) | `open-crafter.vision.mixins.json`, `open-crafter.iris.mixins.json` |
| Status sensor | `client.status` | – |
| Interaction events | `client.interaction` | `open-crafter.interaction.mixins.json` |
| Input executors | `client.input` | `open-crafter.input.mixins.json` |
| Inventory executors | `client.inventory` | `open-crafter.inventory.mixins.json` |
| Hand View | `client.handview` (pure math in `client.handview.anim`, shared easing in `core.math.Easing`) | `open-crafter.handview.mixins.json` |
| Inventory View (backpack fly-in / fly-out, hidden tooltips) | `client.inventoryview` (pure math in `client.inventoryview.anim`) | `open-crafter.inventoryview.mixins.json` |
| Gaze (render-only camera turn) | `client.gaze` (pure math in `client.gaze.anim`) | `open-crafter.gaze.mixins.json` |
| Contact effects (cracks, break shrink, hinge swing, hit push) | `client.contact` (pure math & `EffectClock` in `client.contact.anim`) | `open-crafter.contact.mixins.json` |
| Custom FOV | `client.fov` | `open-crafter.fov.mixins.json` |
| Full Bright (Gamma, Potion, Luminance per dimension) | `client.fullbright` | `open-crafter.fullbright.mixins.json` |
| Hidden crosshair | `client.crosshair` | `open-crafter.crosshair.mixins.json` |
| Temporary block models, chunk-mesh hidden-block overrides & world-submit hooks (shared by contact effects and Hand View) | `client.worldblock` | `open-crafter.worldblock.mixins.json` |
| Shader mod detection (shared) | `client.compat` | – |
| Settings screen | `client.config` | – |

---

## 2. Recording Encoder Layers (`src/encoder`)

Enforced automatically by `EncoderArchitectureTest` in `./gradlew encoderTest`. Lower layers never import `pipeline`, and `format`, `config`, `translate`, `quality`, `output`, and `pipeline` have **zero** `net.minecraft.*` / `com.mojang.*` imports.

| Layer | Package | Responsibilities |
|---|---|---|
| L0 Format | `encoder.format` | `.mcrec`/`.tar` readers, `RecordingClip`, `VarInts`, `EncoderVersion` |
| L1 Config | `encoder.config` | `EncodeConfig` (incl. `Preprocess` toggles & numeric limits), `ViaConfig`, `QualityConfig`, `LabelConfig`, `Job`, `RenderDevice` (`EnvPatch`) |
| L2 Translate | `encoder.translate` | Optional ViaVersion/ViaBackwards translation (`ViaRuntime`, `ProtocolNormalizer`, `RecordingTranslator`) |
| L2 Quality | `encoder.quality` | Configurable session/clip quality filtering (`QualityFilter`, `QualityMain`) and gameplay labeling (`GameplayLabels`, `LabelMain`) with reusable raw telemetry caching (`PacketScan`) |
| L2 Output | `encoder.output` | `FrameSink`, `DirectBufferPool`, `EpisodeWriter`, `RgbVideoWriter`, `ArrayStreamWriter`, `StreamFrameSink`, `StreamProtocol`, `EpisodeMetadataJson` |
| L3 Preprocess | `encoder.preprocess` | Composable replay cleaning passes (`ReplayPreprocessor`, `RotationMerger`/`ExcursionFinder`, `SlotPruner`/`SlotDwellPlan`, `OffhandAirplaceRewriter`, `SilentSwapExpander`, `OutOfWorldDigFilter`, `PacketInspect`) |
| L4 Client | `encoder.client` | Fabric worker mod (`EncoderClient`, `ReplayHooks`, `ReplaySession`, `ReplayBootstrap`, `TickPipeline`, `FramePacer`, `ReplayOutput`, `StreamDaemon`, `MotionReplayer`/`RotationTracker`/`VehicleMotion`, `ActionReplayer`/`DigTracker`/`AutoInventoryController`) |
| L5 Mixin | `encoder.mixin` | Thin `*ReplayMixin` / `FramerateLimitTrackerMixin` hooks delegating to `encoder.client.ReplayHooks` plus `*Accessor` interfaces |
| L5 Pipeline | `encoder.pipeline` | Headless orchestration & CLI (`WorkerProfile`, `WorkerLaunch`, `WorkerPool`/`WorkerProcessMonitor`, `JobScheduler`, `CliArgs`, `EncodeMain`, `StreamPrepMain`) |

---

## 3. Python Package Layers (`python/opencrafter`)

- **Live client (`client.py`, `_transport.py`, `discovery.py`, `frames.py`, `vision.py`, `inventory.py`, `input.py`, `status.py`, `sensors.py`)**: typed RPC/event client and zero-copy shared-memory frame reader.
- **Episodes (`episode.py`, `flowviz.py`)**: context-managed `.ocs`/video/meta `Episode`, iterable `EpisodeFrame`, `EncodedDataset`, and flow/depth preview rendering.
- **Encoder commander & streaming dataloaders (`replay/`)**: strictly acyclic DAG (`config` / `protocol` / `profile` / `pool` → `clips` / `runtime` → `models` / `pipeline` → `adapters` / `worker` → `dataset`) driving both offline encoding (`encode_recordings`, `filter_recordings`, `label_recordings`, `translate_recordings`) and on-the-fly streaming (`PacketDataset`, PyTorch / TensorFlow / JAX-NumPy / HuggingFace).
- **Unified CLI (`cli.py`, `opencrafter` / `python -m opencrafter`)**: `games`, `devices`, `filter`, `label`, `encode`, `flowviz`.

---

## Mod Internals

Settings live in `core.config` (`ConfigStore`, one POJO per area). The settings screen edits a
copy and hands it back with `ConfigStore.replace`; `onReplace` listeners apply it (the
transport reopens when its settings changed, vision takes the new rate, Hand View and input
read the live settings).

Modules register **ops** in the `HandlerRegistry` (op name → handler + `ThreadAffinity`)
and non-visual sensors in the `SensorRegistry` (sound etc. can be added later the same way).
Modules add per-frame metadata through `FrameAnnotators` (the vision sensor calls them for each
captured frame). Client modules that react to the player's in-world actions subscribe to
`client.interaction.Interactions` instead of hooking clicks themselves.
Op names are `<area>.<verb>`, e.g. `input.rotate`, `vision.configure`.

### Extension entrypoints

Other mods can plug into open-crafter without touching it (the recording encoder, `docs/encoder.md`,
is one):

| Entrypoint | Type | Effect |
|---|---|---|
| `open-crafter:modules` | `ModModule` | installed after the built-in modules, with the same `ModContext` (ops, sensors, frame annotators) |
| `open-crafter:frames` | `FramePublisher` | receives captured frames in-process instead of the shared-memory ring (at most one) |

A `FramePublisher` that returns `lossless() == true` gets every captured frame: the vision sensor
waits for the GPU instead of dropping a frame whose readback buffers are all in flight. All
open-crafter animations and timestamps read the game clock (`Util.getNanos()`), so a tool that
drives that clock (the encoder) paces them with everything else.

## Threading rules

- The game main thread never blocks: no socket I/O, no waiting on futures, no locks
  contended by the transport, no GPU→CPU synchronous readback.
- The transport owns its own threads. `ThreadAffinity.MAIN` handlers are queued with
  `Minecraft.execute` (drained at the start of every loop iteration, i.e. every frame)
  and run in the order they arrived on a connection.
- GPU readback is asynchronous (`CommandEncoder.copyTextureToBuffer` with a callback,
  mapped on a later frame), like vanilla `TracyFrameCapture`.

## Backend protocol

### Pairing

Each game writes a discovery file into a per-user directory that the backend also searches
(`$XDG_RUNTIME_DIR/open-crafter`; inside a Flatpak `$XDG_RUNTIME_DIR/app/<id>/open-crafter`,
the folder the sandbox shares with the host; `<temp dir>/open-crafter` on macOS and Windows).
It names the endpoint, the TCP token if any, and the frame ring. `Client()` needs no
arguments on Linux (native or Flatpak launchers), macOS and Windows. Manual overrides: the
Connection tab of the settings screen in game, `Client("<endpoint>")` or `OPENCRAFTER_*`
environment variables in Python. Details in `docs/PROTOCOL.md` §1.1–1.3.

### Control channel: Unix domain socket or loopback TCP

- Unix socket by default; TCP on `127.0.0.1` on Windows (CPython has no `AF_UNIX` there), with
  a token as the first message.
- Framing: `u32 little-endian length` + one MessagePack map.
- Request: `{"id": int, "op": str, "args": map}` → response
  `{"id": int, "ok": true, "result": any}` or `{"id": int, "ok": false, "error": str}`.
- Fire-and-forget: a request without `"id"` gets no response (use for high-rate
  streaming such as key holds / rotation). Errors are then logged only.
- `{"op": "batch", "args": {"calls": [{"op":..., "args":...}, ...]}}` runs all calls in
  order within the same main-thread drain; result is the list of per-call results.
- Events (server push): `{"event": str, "data": map}`. On connect the server sends
  `hello` with protocol version, shared-memory path and the op list.

### Frame channel: shared memory ring

A memory-mapped file (`/dev/shm/open-crafter-<instance>` on Linux outside Flatpak, `<discovery dir>/<instance>.ring` inside Flatpak / macOS / Windows) holding
a small header and N slots (default 3). Each slot carries a stream table (name, dtype,
channels, width, height, offset) so any combination of streams can be in one frame;
a per-slot sequence lock lets the backend read the latest frame without syscalls.
The exact byte layout is specified in `docs/PROTOCOL.md` (transport owns it).

## Vision streams

All streams share the framebuffer resolution, row-major, **top row first**, identical on
OpenGL and Vulkan, with or without shader packs.

| Stream | dtype × channels | Meaning |
|---|---|---|
| `rgb` | u8 × 4 | Final presented image (world, hand, HUD, menus), RGBA with A = 255 |
| `optical_flow` | f32 × 2 | Forward ground-truth optical flow, pixels, +x right, +y down |
| `scene_flow` | f32 × 3 | Forward 3D motion of the surface relative to the world, blocks, frame k-1 camera axes (x right, y down, z forward); HUD: (dx, dy, 0) pixels |
| `depth` | f32 × 1 | Planar view depth of this frame, blocks; `+inf` = nothing rendered (sky, void), `0` = HUD/menu |
| `flow_occluded` | u8 × 1 | 1 = this pixel's surface is not visible in the next frame; ignore its flows |

Flow semantics: frame *k* carries `optical_flow_{k-1→k}` and `scene_flow_{k-1→k}` defined on
the **pixel grid of the previous published frame k-1**: pixel p of frame k-1 shows surface
point S; `optical_flow[p]` is where S projects in frame k minus p, `scene_flow[p]` is how far S
moved in the world (static geometry: 0). `depth` is frame k's own (details: `docs/ops/vision.md`). "Published" matters: with a 20 Hz push rate the
flow spans the two pushed frames, not two consecutive rendered frames.
`flow_occluded[p] = 1` when S is hidden in frame k (behind something, mined/removed,
left the view, entity despawned). HUD/menu pixels that stay put have flow 0 and are not
occluded; GUI elements that move (carried item, items moved between slots, scrolling) get
their own motion, and what they newly cover is occluded.
Rigid world geometry and entities are exact; particles are included when feasible.

## Ops & Executors (summary)

- Core (`CoreOpsModule`): `ops.list`, `sensors.list`, and `sensor.read` for live op introspection
  and reading any registered sensor (see `docs/ops/core.md`).
- `input.*`: relative rotation, attack/use (left/right click), hotbar selection, any
  `KeyMapping` by id (respecting the user's binding), raw screen keys (Esc, Enter, ...),
  text typing. Holds are leases: re-asserting a key keeps it held; it is released if not
  re-asserted within `input.holdLeaseMillis`, or explicitly, and all holds are released when
  the last backend disconnects (`BackendLifecycle`).
- `inventory.*`: every container interaction the vanilla client can send.
- Each module documents its ops in `docs/ops/<module>.md` and ships Python wrappers in
  `python/opencrafter/`.
