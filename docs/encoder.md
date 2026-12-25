# Recording encoder

Turns packet recordings (the `.mcrec` recorders) into datasets or live tensor streams: it replays
each recording in headless 26.3 worker clients running open-crafter and outputs what open-crafter's
sensors saw, frame by frame. It is a standalone headless engine **never shipped inside the gameplay
mod jar**: its code lives in `src/encoder` and builds as a separate Fabric mod (`./gradlew encoderJar`
→ `open-crafter-encoder-<ver>.jar`) loaded only by encoder worker clients. The official commander for
researchers is the `opencrafter` Python package (`opencrafter.replay` and the `opencrafter` CLI).

## Selecting training clips (Quality Filtering)

Run the filter against the finalized packet folder (from Python via `opencrafter.replay.filter_recordings(...)`,
`opencrafter filter ...`, or Gradle). It needs Java 25 and supports Minecraft 26.3 natively plus optional
ViaVersion translation for older/newer recordings (`via.enabled`, `true` by default). No Minecraft client starts.

```bash
./gradlew filterRecordings -Pinput=/mnt/Dataset/AnarchyMC/packets \
  -Poutput=/mnt/Dataset/AnarchyMC/filtered -PqualityCache="$HOME/.cache/opencrafter/anarchy" \
  -Pworkers=2 [-Pconfig=quality.json]
./gradlew encode -Pinput=/mnt/Dataset/AnarchyMC/filtered/clips.jsonl -Poutput=/path/to/episodes
```

All AnarchyMC/`reed` thresholds below are the **defaults** in `QualityConfig` (`-Pconfig=quality.json`
or Python `QualityConfig(...)`) and can be overridden without editing code (including `strictMetadata: false`
for flat directories or recordings without `connectionId`/`recordingId` headers, per-rule toggles, and `via`
settings). Because `PacketScan` caches raw 1-second telemetry rather than filter decisions, re-running with
different `QualityConfig` thresholds reuses the cache.

Use a **new output directory** for each snapshot. The filter only reads the source tree.
It scans finalized `.mcrec` files, checks the segment chain and block integrity, and skips
unfinished files. It never edits or moves the originals. The gzip cache (by default
`<output>.cache`) includes position and activity summaries. Keep it private. Reuse the
cache with the same append-only source and a new output path to include later downloads.
Use a fresh cache after changing packet extraction or replacing source files in place.

| Output | Use |
|---|---|
| `clips.jsonl` | Full selection. Each line names a source, connection and interval `[startMicros, endMicros)` on the same clock as `replay.recording_micros`. |
| `whole/` | Symlinks to just the recordings that pass for the full playable duration. These are already included in the clip list. |
| `audit.jsonl` | One row per source recording with a rejection reason or all kept and rejected intervals. Time before the first interval is loading. |
| `summary.json` | Counts and disjoint durations in microseconds. Damaged files without a readable duration contribute zero time. |

The encoder replays from the beginning to restore world state and writes **one episode per
clip**. Long recordings with many cuts require repeated replay. Use `startSeconds: 0` with
a clip list. An optional `maxSeconds` caps each clip. Source paths in generated lists
are absolute. Relative paths in hand-edited lists resolve beside the list.

### Filtering rules

The last observed timestamp across a `connectionId` must reach 120 seconds. A death,
dimension change or size split does not restart the timer. Missing later files may make
a connection look short until the next snapshot. Recording IDs are deduplicated.
A bad bootstrap, gap, unreadable segment, missing world or death before load excludes
the recording. Selection starts at PlayerLoaded and ends at death or the last packet.

The remaining rules are heuristics for training quality. They use one-second bins of
processed inputs, including vehicles, and ignore chat, network housekeeping and raw
client frames. They make decisions about intervals, never about player identities.

- Cut 30 consecutive quiet seconds or an entirely quiet clip. A quiet second has less
  than 0.08 blocks of travel, less than one degree of turn and no key changes or actions.
  Stationary camera work and varied inventory clicks can still qualify.
- Check 60-second windows every five seconds for fixed travel, repeated actions, sparse
  timer-like bursts and looping routes. Check longer routes over 180 seconds as well.
  A route needs at least three cycles with 90% of sampled positions within one block
  of the previous cycle. Repeated acceleration cycles can also qualify on new terrain
  when speed varies by at least 15% of its mean and normalized autocorrelation exceeds
  0.85 after a trough. Constant camera turns of at least one degree per tick qualify
  when the central 50 of 60 samples are within 5% of the median. Regular actions match the mean rate within 20% or half a
  packet in at least 51 of 60 seconds, with little movement, turning or action variety.
  Over three minutes, check for a single action combination in at least 90% of active
  seconds during stationary farming or highly regular, sustained fast travel.
- Exclude missing tick seconds, movement discontinuities (over 150 blocks or at least
  four server position corrections in a second), sustained rates outside 10–30 ticks/s,
  unresponsive controls, and at least 45 seconds per minute of extreme camera turns
  (over 720 degrees/s) or action traffic (at least 40 packets/s).
- Drop leftover intervals shorter than five seconds. Each instant is charged to a single
  reason. Repetitive legitimate play can be flagged, and automation that varies its
  timing can pass. Use the audit when adjusting thresholds.

#### `QualityConfig` reference (`-Pconfig=quality.json` / `opencrafter.replay.QualityConfig`)

Any key omitted keeps its default:

```json
{
  "minSessionSeconds": 120,
  "idleCutSeconds": 30,
  "minClipSeconds": 5,
  "windowSeconds": 60,
  "windowStepSeconds": 5,
  "routeWindowSeconds": 180,
  "quietPathBlocks": 0.08,
  "quietTurnDegrees": 1.0,
  "strictMetadata": true,
  "checkIdle": true,
  "checkDiscontinuity": true,
  "checkTickRate": true,
  "checkSpin": true,
  "checkActionFlood": true,
  "checkPeriodicSpeed": true,
  "checkLoops": true,
  "checkRegularActions": true,
  "checkStationaryFarming": true,
  "maxPathPerSecond": 150.0,
  "maxServerCorrectionsPerSecond": 4,
  "minTicksPerWindow": 600,
  "maxTicksPerWindow": 1800,
  "extremeTurnDegPerSecond": 720.0,
  "constantTurnMinDegPerTick": 1.0,
  "actionFloodPerSecond": 40,
  "periodicSpeedAutocorr": 0.85,
  "loopToleranceBlocks": 1.0,
  "loopMatchRatio": 0.90,
  "via": { "enabled": true, "maxFailureShare": 0.001, "minFailureAllowance": 10, "cacheDir": null }
}
```

### Gameplay labels

To label a filter snapshot without rendering, run

```bash
./gradlew labelRecordings -Pinput=/mnt/Dataset/AnarchyMC/filtered/clips.jsonl \
  -Poutput=/mnt/Dataset/AnarchyMC/filtered/labels [-Pconfig=label.json] [-PviaCache=...]
```

All window radii, thresholds, fallback switches (`enableContextFallback`, `enableClipPriorFallback`),
clip-alignment check (`requireSecondAlignedClips`), and optional `via` translation settings are configurable
via `LabelConfig` (`-Pconfig=label.json` or Python `LabelConfig(...)`) while keeping the tuned defaults below.

Use the original grouped manifest and a new output directory. The task reads the retained
recordings once. It writes only a compressed sidecar and a summary. Keep using the original
`clips.jsonl` for encoding so that changes in activity never reset replay state.

`labels.jsonl.gz` has one row per input line, in order. Match the nested `clip` object
against the input line. Within that clip, select the span containing the frame's
`replay.recording_micros` in `[startMicros, endMicros)`. Spans cover the full clip
exactly once. `dominant` is the label with the most time, with ties resolved in the
order traveling, building, combat. `summary.json` includes the manifest SHA-256,
microseconds by label and evidence, and counts by dominant clip label.

These are heuristic labels. For training, start with spans where `supported` is true.
The classifier uses one-second bins and at most four neighboring bins on either side,
clipped to the retained interval. The first matching condition wins.

| Label | Evidence | Rule |
|---|---|---|
| combat | `fight` | Attack, stab, or damage dealt to or received from another entity within two bins, or two event bins in the window. Includes PvE and PvP. |
| building | `placement` | Use on a block followed within 500 ms by a non-air update at the adjacent face. One match within one bin or two in the window. Corrections can match and some placements lack this update. |
| traveling | `movement` | Movement of at least half a block in two bins, with four blocks of net displacement or twelve of path. Repeated digging with less than eight blocks of displacement is excluded. |

All other spans carry `supported: false`. The nearest supported bin within five seconds
supplies `context`. Otherwise repeated digging is assigned building (`blockWork`, which
can include mining), and at least one block of path is assigned traveling (`slightMotion`).
Remaining pauses use the clip's most common supported activity, falling back to its most
common weak activity (`clipPrior`). If the entire clip lacks evidence, `noSignal` uses
traveling as a placeholder to preserve a three-way split. Exclude these placeholders
from evidence-based analyses. No evidence is borrowed across cuts.

#### `LabelConfig` reference (`-Pconfig=label.json` / `opencrafter.replay.LabelConfig`)

Any key omitted keeps its default (note `requireSecondAlignedClips` defaults to `false`):

```json
{
  "windowRadiusSeconds": 4,
  "contextRadiusSeconds": 5,
  "enableContextFallback": true,
  "enableClipPriorFallback": true,
  "requireSecondAlignedClips": false,
  "movementStepBlocks": 0.5,
  "travelNetBlocks": 4.0,
  "travelPathBlocks": 12.0,
  "digMaxNetBlocks": 8.0,
  "slightMotionBlocks": 1.0,
  "placementConfirmMicros": 500000,
  "minWorldY": -64,
  "maxWorldY": 320,
  "via": { "enabled": true, "maxFailureShare": 0.001, "minFailureAllowance": 10, "cacheDir": null }
}
```

### Cutting non-clip sections (In-place disk saving)

After selecting clips with `filterRecordings` (and optionally labeling them with `labelRecordings`),
you can reclaim non-clip disk space in place by splitting each source recording into standalone,
self-contained clip `.mcrec` files:

```bash
./gradlew cutRecordings -Pclips=/mnt/Dataset/AnarchyMC/filtered/clips.jsonl \
  -Ppackets=/mnt/Dataset/AnarchyMC/packets \
  [-Plabels=/mnt/Dataset/AnarchyMC/filtered/labels/labels.jsonl.gz] \
  [-Pworkers=4] [-Pconfig=cut.json] [-PviaCache=...]
```

Because Minecraft packet recordings are stateful, `CutMain` tracks the full protocol 777 client
state across non-clip sections without launching a Minecraft client:

- **Dead-state elimination & coalescing**: drops chunks unloaded (`ForgetLevelChunk`), overwritten,
  or wiped by `Respawn`/`Login` before the clip; drops entities removed before the clip; coalesces
  surviving entity positions/rotations/velocities using Minecraft 26.3's exact `VecDeltaCodec` and
  `PositionMoveRotation` math; collapses transient traffic (particles, sounds, chat, animations,
  tab-list spam); preserves player inventory/container journals and chunk-cache ordering.
- **TPS-based timemarks**: tracks server TPS (`ClientboundTickingStatePacket`, defaulting to
  `defaultTps = 20.0`), crafts synthetic prefix/sync ticks on the exact `1 / TPS` cadence, ages
  tick-based state (`UpdateMobEffect`, `Cooldown`, `SetTime`, world border lerp) by elapsed ticks,
  and shifts each clip's verbatim `[start - preroll, end + postroll)` window by a constant offset
  so relative packet timing and second/tick alignment are preserved.
- **In-place atomic safety & fail-fast**: writes all split clips for a recording to staged files,
  reads every written clip back to verify CRC32 blocks, trailer, monotonic timestamps, `Login`,
  `PlayerLoaded`, terrain, and balanced bundles, atomically moves them into place, and **only then**
  deletes the original source recording. Any unknown packet ID, malformed payload, packet gap,
  unbalanced bundle, corrupt tail, or verification failure raises `CutException` immediately and
  leaves the original recording untouched (and skips zero-clip pruning if any recording failed).
  `clips.jsonl` (and `labels.jsonl.gz` if passed) are rewritten atomically in place, and
  `cut-summary.json` is written beside `clips.jsonl`.
- **Interrupted runs**: finished recordings are logged in `.clips.jsonl.cut-journal` before their
  originals are deleted. Run the same command again to continue; the manifest and labels are
  rewritten at the end. Labels must belong to the same `clips.jsonl`, otherwise nothing is cut.
- **Pruning**: `-Ppackets` deletes every recording there that has no clip in `clips.jsonl`, except
  files that arrived after `clips.jsonl` was written. Leave it out while recordings are syncing.

What a cut clip does not keep:

- Raw client frames (`rawC2S`, format 2) are dropped for good. The encoder never reads them.
- Renders are not byte-identical to those of the original. Even two renders of the *same*
  recording differ (animation time, particles and entity randomness). Counters that run from the
  join also restart: `recorded_ticks`, `recording_micros`, interaction ids and full turns in
  `yaw_raw`. Item use that began before the preroll is not resumed.
- Every clip carries its own world snapshot, so small recordings can grow. The savings come from
  long recordings with little selected time.

#### `CutConfig` reference (`-Pconfig=cut.json` / `opencrafter.replay.CutConfig`)

Any key omitted keeps its default:

```json
{
  "prerollSeconds": 2.0,
  "postrollSeconds": 2.0,
  "defaultTps": 20.0,
  "verifyOutput": true,
  "pruneZeroClipRecordings": true,
  "via": { "enabled": true, "maxFailureShare": 0.001, "minFailureAllowance": 10, "cacheDir": null }
}
```

## Running it

```bash
./gradlew encode -Pinput=<recording or folder> -Poutput=<datasets folder>
```

| Property | Default | |
|---|---|---|
| `-Pinput` | | a `clips.jsonl` selection, a recording (`.tar` session, `.mcrec`/`.mcrec.part` file, session folder) or a folder searched recursively |
| `-Poutput` | | one episode folder per recording is written here |
| `-Pworkers` | cores / 3, at most 4 | worker clients running at once |
| `-Pconfig` | built-in defaults | capture settings, a JSON file (below) |
| `-Pprofile` | `run/` | game profile every worker copies |
| `-Pgpu` | `auto` | Linux renderer selection (`RenderDevice.resolve()`): `auto`, `cpu-auto` (`cpu_auto`, `cpu-igpu`), `discrete`, `integrated` (`igpu`), `cpu` (`software`), PCI address (e.g. `0000:0c:00.0`), render node (`renderD128` / `/dev/dri/renderD128`), or GPU index (`0`, `gpu:0`, `cuda:0`) |
| `-Pbackend` | `profile` | use the profile setting or request `opengl` or `vulkan` |
| `-Pdisplay` | `offscreen` | `offscreen` (no window), `xvfb` (private X server), `native` (visible windows) |
| `-Pretries` | 1 | extra attempts for a recording whose worker failed |
| `-PstallMinutes` | 10 | a worker with no progress for this long is killed |
| `-Pforce` | | redo recordings whose episode already exists |
| `-PreserveGb` | 20 | disk space on the output drive that is never used (see below) |

Recordings whose episode already exists are skipped, so the same command can be repeated to pick
up new recordings or retry failures. `encode-report.json` in the output folder lists what was
done, what failed and why. Worker logs are in `<output>/.encoder/logs/`.

**Disk space.** An episode folder is complete once it has `episode.json` (written last); anything
less is never left behind: a job that fails for good has its folder deleted, and a later run deletes
what a killed run left. Before a recording starts, its episode size is estimated (session length ×
a byte rate: first a high guess, then the highest rate measured on this run's finished episodes,
+15%). It starts only if that fits in the free space minus `-PreserveGb` and what the running jobs
still need; among the jobs that fit the longest goes first, so short ones fill what is left at the
end. Should the disk still drop below half the reserve, the job with the most left to write is
stopped and its folder deleted. When nothing more fits, the run stops and writes
`ENCODE-PAUSED.md` into the output folder: what is encoded, what is not, and the command to
continue, which is the same command again (it is removed by a run that leaves nothing pending).
The estimate uses session metadata or the final segment trailer when available, falling back
to file size for unfinished recordings. Translated copies (`.encoder/native/`) are deleted
once their episode is done.

**The profile.** Each worker's game directory is a copy of the dev client's `run/` folder: mods,
`options.txt` (GUI scale, render distance, graphics, FOV, ...), mod configs, shader packs and
resource packs. Configure everything there with `./gradlew runClient` and the encoder uses it.
`mods/`, `shaderpacks/`, `resourcepacks/`, and `resources/` are symlinked; everything else is
copied afresh per worker slot at the start of every run (`<output>/.encoder/workers/`). Worlds,
logs, crash reports, screenshots, auth/account files (`launcher_accounts.json`,
`launcher_profiles.json`, `usercache.json`, `realms_persistence.json`, `usernamecache.json`), and
heavy runtime directories (`assets/`, `libraries/`, `versions/`, `runtime/`, `natives/`, `.fabric/`,
`.mixin.out/`, `replay_recordings/`, `schematics/`, `backups/`, `webcache2/`) are skipped. The
worker sets the capture size, disables fullscreen and onboarding, applies any backend override and
disables vsync, frame limiting, pause on lost focus and sound.
A replay has no network, so proxy handlers that client mods put on
connections (e.g. a SOCKS proxy) are removed from the replay connection.

### Headless rendering on Linux

The default is 864×480 landscape at 20 fps. For example, to use an AMD integrated GPU with Vulkan
and a fresh profile, run

```bash
./gradlew encode -Pinput=recordings -Poutput=datasets -Pprofile=build/empty-profile \
  -Pgpu=integrated -Pbackend=vulkan
```

Keep `-Pdisplay=offscreen` whether a monitor is attached to either GPU or the machine is headless.
Workers clear `DISPLAY` and `WAYLAND_DISPLAY` and use SDL offscreen. Install `xvfb-run` and
`xauth` for Vulkan drivers that lack `VK_EXT_headless_surface`. The encoder automatically
retries that failure on a private X server with the same renderer and backend. Set
`-Pdisplay=xvfb` to use it from the start. Use mods compatible with the requested backend.

- `auto` inherits driver preferences. Explicit requests change only the worker environment.
- `cpu-auto` (aliases `cpu_auto`, `cpu-igpu`) uses an accessible integrated GPU when present and
  falls back to Mesa software rendering (`cpu`), never touching discrete GPUs.
- `integrated` (`igpu`) and `discrete` select the first matching accessible Linux DRM render node.
  You can also select a device directly by render node (`renderD128` or `/dev/dri/renderD128`),
  GPU index (`0`, `gpu:0`, or `cuda:0` for NVIDIA), or PCI address shown by `ls -l /dev/dri/by-path/`
  (e.g. `-Pgpu=0000:0c:00.0`). Hardware selection requires driver access under `/dev/dri` and the
  appropriate EGL or Vulkan driver (NVIDIA or Mesa). AMD classification uses the kernel KFD topology.
  Selection between multiple NVIDIA cards using the same driver is not guaranteed.
- `cpu` (alias `software`) uses Mesa software rendering (llvmpipe for OpenGL, Lavapipe for Vulkan)
  and software video encoding. Install the Mesa drivers and ffmpeg with libx265. Start with `-Pworkers=1`.

The worker checks the selected renderer and backend before capture. See `renderer` and
`graphics_backend` in `episode.json` for what Minecraft used. Use a new output folder or
`-Pforce` when changing settings to re-encode completed episodes.

### Capture settings (`-Pconfig`)

Any key left out keeps its default.

```json
{
  "fps": 20,
  "tickPhase": 0.5,
  "width": 864, "height": 480,
  "gpu": "auto", "backend": "profile",
  "streams": ["rgb"], // optional: e.g. ["rgb", "optical_flow", "flow_occluded"]
  "rgb": { "encoder": "auto", "quality": 8, "preset": "", "pixelFormat": "yuv444p10le", "file": "rgb.mkv", "extraArgs": [] },
  "opticalFlow": { "precision": "f16", "q16Scale": 16, "zstdLevel": 3 },
  "sceneFlow": { "precision": "f16", "q16Scale": 64, "zstdLevel": 3 },
  "depth": { "precision": "f16", "zstdLevel": 3 },
  "chunkSettleFrames": 30,
  "startSeconds": 0, "maxSeconds": 0,
  "s2cDelayMillis": -1,
  "serverResourcePacks": false,
  "useProfileMainHand": true,
  "preprocess": {
    "enabled": true,
    "slotPruning": true,
    "rotationMerging": true,
    "offhandAirplace": true,
    "silentSwapExpansion": true,
    "outOfWorldDigs": true,
    "autoCloseInventory": true,
    "snapTeleports": true,
    "maxDigReachBlocks": 10.0,
    "maxActiveDigDistance": 8.0,
    "maxIdleDigTicks": 40,
    "inventoryCloseGraceTicks": 20,
    "rotationLookaheadTicks": 20,
    "teleportSnapDistance": 5.0,
    "minWorldY": -64,
    "maxWorldY": 320
  },
  "via": {
    "enabled": true,
    "maxFailureShare": 0.001,
    "minFailureAllowance": 10,
    "cacheDir": null
  }
}
```

| Key | Meaning |
|---|---|
| `fps` | captured frames per second of recording time; ticks always run at the recorded rate |
| `tickPhase` | where each frame falls within its tick when `fps` is a multiple of 20 (0 = right after a tick) |
| `width`, `height` | framebuffer size |
| `gpu`, `backend` | same choices as above. Command-line settings take precedence |
| `streams` | open-crafter vision streams (see `docs/ops/vision.md`): `rgb`, `optical_flow`, `scene_flow`, `depth`, `flow_occluded`; default `["rgb"]`. The old name `flow` is now `optical_flow` and is rejected |
| `rgb.encoder` | `auto` tries `hevc_nvenc` for NVIDIA or automatic device selection, otherwise uses `libx265`. You can specify an ffmpeg encoder such as `libsvtav1` or `ffv1` (lossless) |
| `rgb.quality` | constant QP for NVENC, CRF otherwise (lower is better); ignored by lossless encoders |
| `rgb.preset` | empty = per encoder (NVENC `p6`, x265 `fast`, SVT-AV1 `6`) |
| `rgb.pixelFormat` | `yuv444p10le` (default); `yuv420p10le` for smaller files; `bgr0` with `ffv1` for bit-exact RGB |
| `opticalFlow.precision` | `f16` (half floats, default), `f32` (exact), `q16` (int16 fixed point in steps of 1/`q16Scale` px, saturating at ±32767/`q16Scale`); its `zstdLevel` also applies to `flow_occluded` |
| `sceneFlow.precision` | the same choices; `q16Scale` is per block here (and per pixel on the HUD), default 64: steps of 1/64, up to ±512 |
| `depth.precision` | `f16` (default) or `f32`; no `q16`, since fixed point cannot hold `+inf` (see below) |
| `chunkSettleFrames` | while chunk meshes are still being built, render the same instant again (uncaptured) up to this often; 0 = off |
| `startSeconds`, `maxSeconds` | skip / limit captured recording time (0 = all) |
| `s2cDelayMillis` | how long server packets take to reach the replayed client; -1 = the recording's ping |
| `serverResourcePacks` | let the recorded server push resource packs (downloads them) |
| `useProfileMainHand` | keep the replayed player's main hand locked to this profile's `options.txt` `mainHand` setting instead of the recorded player's (`true` by default) |
| `preprocess` | replay preprocessing toggles (`enabled` plus all 7 passes) and numeric limits (`maxDigReachBlocks`, `maxActiveDigDistance`, `maxIdleDigTicks`, `inventoryCloseGraceTicks`, `rotationLookaheadTicks`, `teleportSnapDistance`, `minWorldY`, `maxWorldY`), all defaulting to the tuned values above |
| `via` | optional ViaVersion/ViaBackwards protocol translation (`enabled`, `maxFailureShare`, `minFailureAllowance`, `cacheDir`) |

**Choosing the RGB format.** Minecraft's pixel-art textures carry much of their detail in colour:
converting to 4:2:0 alone, before any compression, limits a frame to about 35.7 dB RGB PSNR, so
every 4:2:0 codec (and AV1's fast encoders, SVT-AV1 and NVENC AV1, only do 4:2:0) smears colour
edges. Measured on a real recording (854×480, 20 fps, against the bit-exact capture):

| RGB setting | Size | RGB PSNR | Cost |
|---|---|---|---|
| **HEVC 4:4:4 10-bit, NVENC, QP 8 (default)** | 2.1 MB/s | 45.8 dB | GPU, almost no CPU |
| HEVC 4:4:4 10-bit, NVENC, QP 14 | 1.1 MB/s | 40.8 dB | GPU |
| HEVC 4:4:4 10-bit, x265 CRF 8 (no NVIDIA GPU) | 2.0 MB/s | 42.6 dB | CPU |
| AV1 4:2:0 10-bit, SVT-AV1 CRF 20 | 0.63 MB/s | 33.9 dB | CPU, heavy |
| HEVC 4:4:4 lossless, NVENC | 4.6 MB/s | 51.8 dB (YUV rounding only) | GPU |
| FFV1, `bgr0` | 5.7 MB/s | bit-exact | CPU, light |

The video is full-range BT.709 and tagged so. Decode it with `Episode.rgb_frames()` or any decoder
that honours the tags: one that assumes BT.601 limited range (a common default) gets 27 dB.

Other streams: optical flow at `f16` about 4 MB/s (15× smaller than raw float32, half precision
kept exactly), `q16` about 1.7 MB/s (36×, 1/16 px); occlusion 0.05 MB/s; metadata 2 KB/s.
Estimated, not yet measured on real episodes: depth at `f16` about 2 MB/s (one smooth channel,
sky costs nothing), at `f32` about twice that; scene flow at `f16` under 1 MB/s (three channels,
but exactly 0 wherever nothing moves). Depth and scene flow are opt-in.

**Depth precision.** `f16` keeps 11 significant bits: the error is at most 1/2048 of the depth
(steps of 1/1024 block at 1-2 blocks, 1/8 at 128-256, 1/4 at 256-512, 1/2 beyond); use `f32`
when far geometry has to be exact. Both keep `+inf` (nothing rendered: sky, void) and `0.0` (HUD)
bit-exactly: they are ordinary IEEE values and the delta coding works on bit patterns, mod 2^16 or
2^32.

## What comes out

One folder per recording:

| File | Content |
|---|---|
| `episode.json` | what was replayed (player, versions, translated from), the capture settings, stats, problems; written last, so its presence means the episode is complete |
| `rgb.mkv` | the RGB video, one video frame per captured frame |
| `optical_flow.ocs`, `scene_flow.ocs`, `depth.ocs`, `flow_occluded.ocs` | the array streams that were captured, one entry per captured frame (random access); `flow_occluded` masks both flows |
| `frames.jsonl.zst` | one JSON line per frame: open-crafter's frame meta (camera, ticks, `interactions`, ...), `sensors` (every non-visual sensor, e.g. `status`) and `replay` (below) |

`replay` is what the recorded player did since the previous frame:
`recording_micros`, `recorded_ticks`, `ticks_since_last_frame`, `keys` (forward, backward, left,
right, jump, sneak, sprint at the last tick), `yaw`/`pitch` (sent at the last tick), `hotbar`, and
`events` (every action packet, in order: `player_action` with action/pos/face, `use_item_on`,
`use_item`, `attack`, `interact`, `container_click`, `container_close`, `set_carried_item`, chat,
commands, ...).

Python (`opencrafter.episode`, `pip install "opencrafter[episodes]"`):

```python
from opencrafter import EncodedDataset, Episode

with Episode("datasets/2026-08-29_10-43-24_Noth1ngLeft-...") as ep:
    flow = ep.stream("optical_flow")[42]  # (H, W, 2) float32, pixels
    occluded = ep.stream("flow_occluded")[42]
    scene = ep.stream("scene_flow")[42]   # (H, W, 3) float32, blocks (HUD: pixels), if captured
    depth = ep.stream("depth")[42]        # (H, W, 1) float32, blocks; inf = nothing rendered, 0 = HUD
    for frame in ep:                      # synchronized EpisodeFrame across available streams + meta
        rgb, meta = frame["rgb"], frame.meta
    # Or iterate metadata / RGB video directly:
    for meta in ep.frames():
        meta["replay"]["keys"], meta["camera"]
    for rgb in ep.rgb_frames():           # (H, W, 3) uint8, decoded with the stream's colour tags
        ...

# Multi-episode dataset with PacketDataset-compatible API (windowing, shuffling, sharding, adapters):
ds = EncodedDataset("datasets/", window_size=16, channels_first=True)
for batch in ds.iter_batches(batch_size=4):
    ...  # also ds.to_torch(...), ds.to_tf_dataset(...), ds.to_hf_dataset(...)
```

To look at the flow, `opencrafter flowviz <episode> preview.mp4` (or
`python -m opencrafter.flowviz <episode> preview.mp4`) writes a side-by-side
video: the RGB on the left, and on the right the same frames with the flow drawn as half-transparent
arrows on a 24 px grid, coloured by direction (`pip install "opencrafter[flowviz]"`, and ffmpeg).
With a `depth` stream a third panel shows it on a log scale (black: nothing rendered, grey: HUD).

## Python commander & CLI

The `opencrafter` Python package can drive every offline stage directly without invoking Gradle per
run (invoking the encoder JVM classpath from `worker-launch.json`):

```python
from opencrafter.replay import (
    CutConfig, EncodeConfig, EncodeOptions, LabelConfig, QualityConfig,
    cut_recordings, encode_recordings, filter_recordings, label_recordings,
    list_render_devices, translate_recordings,
)

devices = list_render_devices()
clips_jsonl = filter_recordings("/data/packets", "/data/filtered", config=QualityConfig(min_clip_seconds=10))
labels_gz = label_recordings(clips_jsonl, "/data/labels", config=LabelConfig())
cut_summary = cut_recordings(clips_jsonl, packets_dir="/data/packets", labels_path=labels_gz, config=CutConfig())
translated = translate_recordings("/data/packets", "/data/native")  # optional standalone ViaVersion step
encode_recordings(
    clips_jsonl, "/data/episodes",
    config=EncodeConfig(width=864, height=480, fps=20, streams=("rgb", "optical_flow", "flow_occluded")),
    options=EncodeOptions(workers=4),
    profile="/path/to/profile",
)
```

Unified CLI (`opencrafter` console script or `python -m opencrafter`):

```bash
opencrafter devices [--json]
opencrafter filter <input_dir> <output_dir> [--cache DIR] [--workers N] [--config quality.json]
opencrafter label <clips.jsonl> <output_dir> [--config label.json] [--via-cache DIR]
opencrafter cut <clips.jsonl> [--packets DIR] [--labels labels.jsonl.gz] [--workers N] [--config cut.json] [--via-cache DIR]
opencrafter encode <inputs...> -o <output_dir> [--config encode.json] [--profile DIR] [--workers N] [--gpu ...] [--backend ...] [--display ...] [--retries N] [--stall-minutes N] [--force] [--reserve-gb N]
opencrafter flowviz <episode_dir> <output.mp4> [--step 24] [--alpha 0.5]
```

**Launch-spec resolution.** Both offline commander APIs and `PacketDataset` resolve `worker-launch.json`
in order: (1) explicit `LaunchSpec` / `launch_spec=` / `OPENCRAFTER_LAUNCH_SPEC`, (2) explicit
`project_dir=` / `OPENCRAFTER_PROJECT_DIR` (runs `./gradlew encoderWorkerLaunch` if missing),
(3) cached runtime `~/.cache/opencrafter/runtime/26.3/worker-launch.json` (respecting `XDG_CACHE_HOME`),
(4) auto-detected dev checkout `build/encoder/worker-launch.json`.

## Rendering on the fly (Python)

When packet archives grow too large to pre-render everything to disk, `opencrafter.replay` streams
raw frames directly from persistent headless worker clients over a local socket (`OCST` v1) — no
video encoding, no `.ocs` compression and no episode files on disk.

Generate the worker launch spec once with `./gradlew encoderWorkerLaunch` (see launch-spec
resolution above).

```python
from opencrafter.replay import FilterConfig, PacketDataset, PreprocessConfig, ReplayConfig

dataset = PacketDataset(
    packets="/mnt/Dataset/AnarchyMC/packets",
    profile="run",
    filter=FilterConfig(quality=True, cache_dir="~/.cache/opencrafter/anarchy", label=True),
    config=ReplayConfig(
        width=640, height=360, fps=20,
        streams=("rgb", "optical_flow", "depth", "flow_occluded"),
        preprocess=PreprocessConfig(enabled=True, rotation_merging=True, slot_pruning=True),
    ),
    window_size=16,
    workers=2,
)
for batch in dataset.iter_batches(batch_size=4):
    ...
```

Device selection (`gpu=`):

- **Unspecified (`gpu=None`, default)**: CPU-only mode. On consumer CPUs with an accessible
  integrated GPU (Intel/AMD iGPU), the iGPU is used automatically for faster rendering while
  leaving discrete training GPUs untouched; otherwise (or if the iGPU fails to initialize) Mesa
  software rendering (`llvmpipe` / Lavapipe) is used.
- **Explicit GPU**: pass `"discrete"`, `"integrated"` / `"igpu"`, a PCI address (`"0000:01:00.0"`),
  a render node (`"renderD128"` / `"/dev/dri/renderD128"`), a GPU index (`0`, `"gpu:0"`, `"cuda:0"`),
  `"auto"`, or `"cpu"` / `"software"` for strict software CPU rendering. Call `list_render_devices()`
  to inspect accessible devices.

Dataloader adapters: `dataset.iter_batches(...)` (NumPy / JAX), `dataset.to_torch(...)` +
`torch_collate` (PyTorch `DataLoader` with automatic `num_workers` and `torch.distributed` sharding),
`dataset.to_tf_dataset(...)` (TensorFlow), `dataset.to_hf_dataset(...)` (HuggingFace), and
`Episode.from_packets(...)` for single-recording streaming.

By default (`workers=None`, `prefetch_size=None` on `PacketDataset`; `render_threads=None`,
`jvm_threads=None`, `jvm_max_heap=None` on `ReplayConfig`), `PacketDataset` auto-tunes worker count,
`LP_NUM_THREADS`, `-XX:ActiveProcessorCount=4`, heap size, and `prefetch_size` for the detected
device and RAM, and skips 3D rendering during pre-roll seeking (only warming up and settling chunk
meshes right before each clip's capture start).

### `.ocs` array streams

`"OCSTREAM1\n"`, u32 header length, header JSON (`"name"`, `"width"`, `"height"`, `"channels"`,
`"encoding"`, `"dtype"`, `"compression": "zstd"`, plus `"scale"` when `encoding` is `q16-delta` and
`scale != 1.0`), then per frame u32 length + one zstd frame, then an index: u64 offset per frame,
u32 frame count, u64 index offset, `"OCSINDEX"` (all big-endian). Encodings: `f16-delta`,
`q16-delta`, `f32-delta` (each channel a plane, each element minus its left neighbour as an
integer bit pattern, then byte planes low to high) and `bits` (numpy `packbits` order). `f16` and
`f32` decode to float32 with infinities and signed zeros as stored; `q16` decodes to stored /
`scale` (it saturates, so it is not used for depth).

## How a replay works

### Versions

The encoder reads `.mcrec` formats 1 and 2. In format 2 it skips raw client frames (flag `0x20`)
and uses the filtered C2S packets the server processed, along with S2C packets and gap markers.
All retained records keep their original timestamps. Translation uses the server protocol and
writes a format 1 copy.

The reader reuses block buffers and schedules ticks in a single pass with three seconds
of look-ahead. A torn final block keeps earlier complete blocks. Check
`problems.recording_warnings` for damaged tails and missing continuations.
Bad headers, recordings without a loaded world and empty capture intervals are reported as
failures in `encode-report.json`. The rest of the batch continues.

A worker only ever decodes its own protocol (26.3). Recordings of any other version are first
translated in the encoder process with **ViaVersion / ViaBackwards** (embedded through ViaLoader),
the same code that lets real clients join servers of other versions: older recordings go forward,
newer ones backward. Two translating connections run side by side, each fed both directions so
Via's trackers see the whole conversation: the native client in front of the recorded server
(translates S2C) and the native server behind the recorded client (translates C2S). The result is
cached as `<output>/.encoder/native/<name>.mcrec`. Supporting a new version means updating the Via
versions in `gradle.properties`; recordings that already are 26.3 need nothing.

Packet ids differ between versions, so the encoder never trusts a recording's `protocolTable`; it
decodes everything with the client's own codec. What cannot be translated is counted in the logs
and `episode.json`.

### The connection

The client connects to the recording instead of a server: a real `Connection` on an in-memory
channel. Recorded S2C bytes go through the real frame decoder and packet codec, so the login,
configuration and play listeners handle them exactly as from a server. Everything the client sends
goes through `Connection.send` (where open-crafter's interaction layer sees it) and is dropped.
Packets that only make sense on a live link are filtered (compression, encryption, transfer,
disconnect, code of conduct, server resource packs unless enabled). A recording without a login
phase (the 26.3 recorder starts at configuration) gets its login made up from its header.

### The player

The recorded client's C2S packets are its input. Each of its ticks is re-enacted in the replay's
tick, in the places the real client does the same work:

- **Actions** (at the start of the tick, screens open or not): through the game mode, exactly as the
  client's own code does. Breaking starts, continues (cracks grow) and finishes when the recorded
  client finished; placing, using, eating, attacking, interacting and inventory clicks all predict
  locally and play their animations; swings follow the 26.3 client's rules. Every prediction gets
  the recorded sequence number, so the server's acknowledgements in the recording resolve it. The
  player's inventory screen opens when the recorded client clicked in it, and the pointer sits on
  the clicked slot.
- **Movement**: the player's own tick runs with the recorded keys (so sneaking, sprinting,
  swimming, item-use slowdown, walk distance and view bobbing come from vanilla code), but its
  movement is steered so the tick ends exactly at the recorded position. The camera turns smoothly
  between the rotations sent at the tick ends. While riding, the player sits where its vehicle
  puts it: a vehicle the client drives (boat, horse) is steered onto the recorded vehicle path the
  same way, any other (minecart) moves with the server's packets.
- **Packets for other mods**: the recorded motion packets are sent at the end of the tick, and
  actions send what the game mode sends, so open-crafter's interaction events, gaze, Hand View and
  contact effects react as they would live.

**Tick timing.** The recorder stamps C2S packets when the server receives them, with network
jitter: replayed as stamped, a tick's input would land 0, 1 or 2 replay ticks apart (measured:
40 % of ticks) and the player would stutter. A client ticks every 50 ms, so the encoder rebuilds
when each tick really ran from the fastest packets around it (and keeps real client stalls). On the
sample recordings 99.9 % of frames then get exactly one recorded tick.

### Time

The game clock (`Util.getNanos()`, read by the tick timer, every vanilla animation and every
open-crafter module) is replaced by a virtual clock. While the world loads it follows real time;
once the recorded client reports `PlayerLoaded` and terrain arrives, it is frozen and
advanced by exactly one frame period (1/`fps`) per captured frame. Frames render as fast as the GPU
allows, but ticks, partial ticks, entity interpolation, chunk fade-in, item glint, Hand View and
every other animation advance at exactly the recorded pace. With `fps` a multiple of 20 every
frame falls at the same `tickPhase` (`partial_tick` in the frame meta).

Some clients send an early load marker. The worker feeds initial terrain before starting
the clock and keeps the intervening filtered inputs for the first replay tick.

Because rendering runs ahead of real time, chunk meshes could lag behind (holes the player never
saw). When packets changed chunks or meshes are pending, the frame is first rendered uncaptured at
the same instant until the renderer (vanilla or Sodium) reports every section built, at most
`chunkSettleFrames` times.

Capture is lossless: the vision sensor waits for the GPU instead of dropping a frame (a
`FramePublisher` can ask for that), and the episode writer encodes on its own thread.

## Verified

For format 2, the encoder and recorder readers agreed on all 1,139,242 retained records
across 40 samples spanning 13 client protocols. The encoder skipped 166,287 raw records.
Short captures succeeded on 39 samples. One session ended before `PlayerLoaded`.
The Python episode reader decoded RGB, both flow streams, occlusion and depth at 864×480
on OpenGL and Vulkan with an RTX 5060, a Ryzen 5 9600X integrated GPU and Mesa software
rendering. The NVIDIA Vulkan run used the automatic Xvfb fallback.

To rerun the format tests on local data, use
`./gradlew encoderTest -PsampleRecordings=/path/to/samples --rerun-tasks`.
The optional test normalizes each sample and reads back the result under
`build/encoder-test-run/normalized/`. Run `encode` separately for rendering tests.

On the three 1.21.11 sample recordings (61 minutes, 2.9 M packets): translation without a single
untranslatable packet; zero S2C/C2S decode errors in the client; every frame exactly 50 ms of game
time at the configured phase; flow aligned with the video (warping frame k by flow k reproduces
frame k−1: median error 0, the remainder at silhouettes, static clouds and alias-prone textures);
headless on the GPU at about 60-75 frames per wall second per worker at 854×480 with the default
profile (Sodium + Iris with a shader pack).

## Known limits

- Client-only state is not in a recording: which screens other than containers were open (chat,
  pause menu, F3, the recipe book), the third-person view, the mouse position. Container screens
  come from the server; the player's own inventory is opened when they clicked in it.
- The camera is the rotation the client sent: clients that spoof rotations (rotation mods) show
  the spoofed view. Mouse movement within a tick is interpolated, not recorded.
- Server packets reach the replay `s2cDelayMillis` after they were sent (default: the recorded
  ping), one value for the whole recording.
- Audio is not captured.
- Respawns and dimension changes show the loading screen for as long as this client needs, not as
  long as the recorded one did.
