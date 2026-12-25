# opencrafter

Python client, encoder commander, episode reader, and ML dataloader library for
[open-crafter](https://github.com/Kelvinlby/open-crafter), a Fabric mod and packet-replay encoder
for Minecraft.

```bash
pip install opencrafter                # live client + encoder commander + on-the-fly replay (numpy + msgpack)
pip install "opencrafter[episodes]"    # + reading pre-encoded episodes on disk
pip install "opencrafter[flowviz]"     # + side-by-side RGB / optical-flow / depth preview videos
pip install "opencrafter[torch]"       # + optional PyTorch IterableDataset / DataLoader adapter
pip install "opencrafter[tensorflow]"  # + optional TensorFlow tf.data.Dataset adapter
pip install "opencrafter[hf]"          # + optional HuggingFace datasets.IterableDataset adapter
```

## 1. Live game client & sensors

Connect to a running Minecraft instance (auto-discovered via local discovery files) to read
zero-copy shared-memory vision streams and control input, inventory, status, and generic sensors:

```python
from opencrafter import Client

with Client() as c:                      # finds the running game automatically
    c.vision.configure(streams=["rgb", "optical_flow", "depth"], rate_mode="fixed_hz", fixed_hz=20)
    print(c.sensors.list(), c.ops_list())

    # Typed wrappers for status, inventory, input, and generic sensors
    player_status = c.status.read()      # or c.sensors.read("status")
    c.inventory.quick_move(36)

    # Batched RPCs, async futures, and event listeners
    res = c.batch(("status.read", {}), ("vision.status", {}))
    future = c.call_async("ops.list")
    c.on("frame", lambda data: None)     # or c.on("*", lambda event, data: ...)

    frames = c.frames()
    latest = frames.latest(copy=True)
    nxt = frames.wait_next(timeout=1.0)
    for frame in frames.iter_frames(max_frames=100, timeout=1.0):
        sample = frame.as_dict(rgb_3ch=True)  # rgb (H,W,3) u8, optical_flow (H,W,2) f32, depth (H,W,1) f32
        c.input.hold(["forward", "sprint"])
```

`opencrafter games` (or `python -m opencrafter`) lists running games.

## 2. Offline encoding & pre-encoded episodes

Command the Java offline quality filter, gameplay labeler, ViaVersion translator, device discovery,
and headless encoder directly from Python or the `opencrafter` CLI, then load encoded episode
directories with `Episode` or `EncodedDataset`:

```python
from opencrafter import EncodedDataset, Episode
from opencrafter.replay import (
    CutConfig,
    DepthStreamConfig,
    EncodeConfig,
    EncodeOptions,
    FloatStreamConfig,
    LabelConfig,
    QualityConfig,
    RgbCodecConfig,
    ViaConfig,
    cut_recordings,
    encode_recordings,
    filter_recordings,
    label_recordings,
    list_render_devices,
    translate_recordings,
)

# Inspect accessible DRM render devices and optionally pre-translate older recordings
devices = list_render_devices()
translated = translate_recordings("/data/raw_1_21", "/data/translated", via=ViaConfig(enabled=True))

# Filter, label, cut non-clip sections in place for disk saving, and encode recordings to disk
clips_jsonl = filter_recordings("/data/raw", "/data/filtered", config=QualityConfig(min_clip_seconds=10))
labels_gz = label_recordings(clips_jsonl, "/data/labels", config=LabelConfig())
cut_summary = cut_recordings(clips_jsonl, packets_dir="/data/raw", labels_path=labels_gz, config=CutConfig())
encode_recordings(
    clips_jsonl,
    "/data/episodes",
    config=EncodeConfig(
        width=640,
        height=360,
        fps=20,
        streams=("rgb", "optical_flow", "scene_flow", "depth"),
        rgb=RgbCodecConfig(encoder="auto", quality=8, pixel_format="yuv444p10le"),
        optical_flow=FloatStreamConfig(precision="f16", q16_scale=16.0),
        scene_flow=FloatStreamConfig(precision="f16", q16_scale=64.0),
        depth=DepthStreamConfig(precision="f16"),
        via=ViaConfig(enabled=True, max_failure_share=0.001, min_failure_allowance=10),
    ),
    options=EncodeOptions(workers=4),
    profile="/path/to/minecraft/profile",
)

# Inspect a single episode
with Episode("/data/episodes/my-episode") as ep:
    for frame in ep:
        rgb, flow, meta = frame["rgb"], frame["optical_flow"], frame.meta

# Load an entire directory of encoded episodes into ML dataloaders
ds = EncodedDataset("/data/episodes", window_size=16, channels_first=True, shuffle=True)
ds.set_epoch(1)
shard0 = ds.shard(0, 2)
for batch in shard0.iter_batches(batch_size=4):
    rgb = batch["rgb"]  # (4, 16, 3, 360, 640) uint8

torch_ds = ds.to_torch(channels_first=True)
tf_ds = ds.to_tf_dataset(include_meta=False)
hf_ds = ds.to_hf_dataset()
```

Preview an episode with `opencrafter flowviz <episode> preview.mp4` (or `python -m opencrafter.flowviz`).

## 3. On-the-fly streaming dataloaders from packet recordings

When packet archives grow too large to pre-render to video, `PacketDataset` streams raw rendered
frames directly from persistent headless Minecraft workers into NumPy/JAX, PyTorch, TensorFlow, or
HuggingFace dataloaders without writing video files to disk:

```python
from opencrafter.replay import FilterConfig, PacketDataset, PreprocessConfig, ReplayConfig, ViaConfig

dataset = PacketDataset(
    packets="/path/to/packets_or_clips.jsonl",
    profile="/path/to/minecraft/profile",          # user profile (options.txt, mods/, resourcepacks/, ...)
    filter=FilterConfig(
        quality=True,                              # offline packet quality filter
        cache_dir="~/.cache/opencrafter/filter",
        label=True,                                # optional combat/building/traveling spans
        allowed_labels=("combat", "building"),
        supported_only=True,
    ),
    config=ReplayConfig(
        # gpu=None (default): CPU-only mode — uses an accessible consumer iGPU if present
        # (never touching discrete training GPUs), falling back to software llvmpipe.
        width=640,
        height=360,
        fps=20,
        streams=("rgb", "optical_flow", "depth", "flow_occluded"),
        preprocess=PreprocessConfig(enabled=True, slot_pruning=True, rotation_merging=True),
        via=ViaConfig(enabled=True, cache_dir="~/.cache/opencrafter/via"),
    ),
    window_size=16,
    workers=2,
)

# Plain Python / NumPy / JAX batches
for batch in dataset.iter_batches(batch_size=4):
    rgb = batch["rgb"]                 # (4, 16, 360, 640, 3) uint8
    flow = batch["optical_flow"]       # (4, 16, 360, 640, 2) float32

# PyTorch DataLoader (automatic worker & distributed sharding + thread/heap scaling)
from torch.utils.data import DataLoader
from opencrafter.replay import torch_collate

loader = DataLoader(dataset.to_torch(channels_first=True), batch_size=4, num_workers=4, collate_fn=torch_collate)

# TensorFlow & HuggingFace
tf_ds = dataset.to_tf_dataset()
hf_ds = dataset.to_hf_dataset()
```

Single-recording convenience API:

```python
from opencrafter import Episode

with Episode.from_packets("recording.mcrec", profile="/path/to/profile") as ep:
    for frame in ep:
        rgb, meta = frame["rgb"], frame.meta
```

## CLI overview

```bash
opencrafter --version
opencrafter games [--json]
opencrafter devices [--json] [--launch-spec PATH] [--project-dir DIR]
opencrafter filter <input_dir> <output_dir> [--cache DIR] [--workers N] [--config quality.json] [--launch-spec PATH] [--project-dir DIR]
opencrafter label <clips.jsonl> <output_dir> [--config label.json] [--via-cache DIR] [--launch-spec PATH] [--project-dir DIR]
opencrafter encode <inputs...> -o/--output <dir> [--config encode.json] [--profile DIR] [--workers N] \
    [--gpu SELECTOR] [--backend profile|opengl|vulkan] [--display offscreen|xvfb|native] \
    [--retries N] [--stall-minutes N] [--force] [--reserve-gb N] \
    [--launch-spec PATH] [--project-dir DIR]
opencrafter flowviz <episode_dir> <output.mp4> [--step 24] [--alpha 0.5]
```

## Runtime discovery & environment variables

The encoder and streaming replay helpers locate `worker-launch.json` in this order:

1. Explicit `launch_spec=` / `--launch-spec` or `OPENCRAFTER_LAUNCH_SPEC`
2. Explicit `project_dir=` / `--project-dir` or `OPENCRAFTER_PROJECT_DIR`
3. Cached runtime at `$XDG_CACHE_HOME/opencrafter/runtime/26.3/worker-launch.json`
   (defaults to `~/.cache/opencrafter/runtime/26.3/worker-launch.json`)
4. Auto-detected repository checkout (`build/encoder/worker-launch.json`, built via `./gradlew encoderWorkerLaunch`)
