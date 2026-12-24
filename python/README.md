# opencrafter

Python client and dataset loader for [open-crafter](https://github.com/Kelvinlby/open-crafter), a
Fabric mod for Minecraft that exposes the game to programs: vision streams (RGB, optical and scene
flow, depth, ...) through shared memory, input, inventory and status over a local socket, reading
pre-encoded episodes, and **on-the-fly rendering directly from packet recordings** into ML dataloaders.

```bash
pip install opencrafter                # live game client + on-the-fly packet replay (numpy only)
pip install "opencrafter[episodes]"    # + reading pre-encoded episodes on disk
pip install "opencrafter[flowviz]"     # + side-by-side RGB / flow-arrow preview videos
pip install "opencrafter[torch]"       # + optional PyTorch IterableDataset / DataLoader adapter
```

## Live game client

```python
from opencrafter import Client

with Client() as c:                      # finds the running game by itself
    c.vision.configure(streams=["rgb", "optical_flow"], rate_mode="fixed_hz", fixed_hz=20)
    frames = c.frames()
    f = frames.wait_next(timeout=1)      # f["rgb"] (H,W,4) u8, f["optical_flow"] (H,W,2) f32
    c.input.hold(["forward", "sprint"])
```

`python -m opencrafter` lists running games.

## On-the-fly rendering from packet recordings

When packet archives grow too large to pre-render to video, `opencrafter.replay` reads `.mcrec` /
`.tar` / `clips.jsonl` recordings, applies quality filters, gameplay labels and replay preprocessing,
and streams raw rendered frames directly from persistent headless Minecraft workers without writing
video files to disk:

```python
from opencrafter.replay import FilterConfig, PacketDataset, PreprocessConfig, ReplayConfig

dataset = PacketDataset(
    packets="/path/to/packets_or_clips.jsonl",
    profile="/path/to/minecraft/profile",          # user profile (options.txt, mods/, resourcepacks/, ...)
    filter=FilterConfig(
        quality=True,                              # offline 26.3 packet quality filter
        cache_dir="~/.cache/opencrafter/filter",
        label=True,                                # optional combat/building/traveling spans
        allowed_labels=("combat", "building"),
        supported_only=True,
    ),
    config=ReplayConfig(
        # gpu=None (default): CPU-only mode — automatically uses an accessible consumer iGPU
        # if present (never touching discrete training GPUs), falling back to software llvmpipe.
        # Specify gpu="discrete", "integrated", "0000:01:00.0", "renderD128", "cuda:0", 0, or "cpu".
        width=640,
        height=360,
        fps=20,
        streams=("rgb", "optical_flow", "depth", "flow_occluded"),
        preprocess=PreprocessConfig(enabled=True, slot_pruning=True, rotation_merging=True),
    ),
    window_size=16,
    workers=2,
)

# Plain Python / NumPy / JAX batches
for batch in dataset.iter_batches(batch_size=4):
    rgb = batch["rgb"]                 # (4, 16, 360, 640, 3) uint8
    flow = batch["optical_flow"]       # (4, 16, 360, 640, 2) float32

# PyTorch DataLoader (automatic worker & distributed sharding)
from torch.utils.data import DataLoader
from opencrafter.replay import torch_collate

loader = DataLoader(dataset.to_torch(channels_first=True), batch_size=4, num_workers=4, collate_fn=torch_collate)

# TensorFlow & HuggingFace
tf_ds = dataset.to_tf_dataset()
hf_ds = dataset.to_hf_dataset()
```

For a single recording with the same ergonomics as `Episode`:

```python
from opencrafter.episode import Episode

with Episode.from_packets("recording.mcrec", profile="/path/to/profile") as ep:
    for frame in ep:
        rgb, meta = frame["rgb"], frame.meta
```

Point to a built worker launch spec via `launch_spec=...` (or `OPENCRAFTER_LAUNCH_SPEC`) or a
checkout via `project_dir=...` (or `OPENCRAFTER_PROJECT_DIR`, generated once by
`./gradlew encoderWorkerLaunch`).

## Pre-encoded episodes

Pre-encoded episodes are read with `opencrafter.episode.Episode`; `python -m opencrafter.flowviz
<episode> preview.mp4` renders a preview. See the [repository](https://github.com/Kelvinlby/open-crafter)
for the protocol and encoder documentation.
