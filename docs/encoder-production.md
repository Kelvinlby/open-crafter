# Encoder & On-the-Fly Replay: Production Aim and Gap Assessment

This document defines the productization goal for `open-crafter`'s recording encoder (`src/encoder`) and Python on-the-fly replay package (`python/opencrafter/replay`), summarizes what is already in place (as of `b66ba8f`), and lists what is currently lacking so an implementing agent can re-evaluate and close the gaps.

## 1. Production Aim & Target Scope

Make `open-crafter`'s encoding and on-the-fly replay pipeline a clean, general-purpose tool/package that **any external user with their own `.mcrec` packet dataset** can install, configure, and run—either offline (writing episodes to disk) or on the fly into ML dataloaders (PyTorch, TensorFlow, JAX/NumPy, HuggingFace).

### Explicit Scope & Assumptions
1. **Input format**: Users already produce `.mcrec` recordings using the companion recorder project (we do not need to support third-party formats like `.mcpr`).
2. **Primary platform & game version**: **Linux** and **Minecraft 26.3** (Java 25, protocol 777) are the primary supported targets. Recordings from other Minecraft versions should remain **optionally** supported via ViaVersion / ViaBackwards translation.
3. **Defaults vs. configurability**: Our battle-tested AnarchyMC parameters (e.g. 2-minute minimum session, idle/bot filters, replay preprocessing passes, auto-tuned CPU/iGPU worker defaults) should stay as the **default configuration**, **provided users can override thresholds and toggle rules** for their own datasets without editing source code.

---

## 2. What Is Already Ready

| Area | Status | Key Files |
|---|---|---|
| **Packet reading (`.mcrec` v1/v2, `.tar`, `_sN` splits, torn tails)** | Ready | `src/encoder/.../format/Recording.java`, `SegmentReader.java` |
| **Capture, codecs & stream config** (`fps`, resolution, `streams`, `tickPhase`, `chunkSettleFrames`, `s2cDelayMillis`, `useProfileMainHand`, GPU/iGPU/CPU selection) | Ready | `src/encoder/.../pipeline/EncodeConfig.java`, `RenderDevice.java`, `python/opencrafter/replay/config.py` |
| **User-provided Minecraft profile isolation** (`options.txt`, `mods/`, `shaderpacks/`, `resourcepacks/`, `config/`) | Ready | `src/encoder/.../pipeline/WorkerProfile.java` |
| **On-the-fly CPU/iGPU/GPU streaming & ML dataloaders** (persistent OCST v1 workers, fast pre-roll seeking, windowing, shuffling, sharding, PyTorch/TF/HF/NumPy adapters) | Ready | `src/encoder/.../client/StreamDaemon.java`, `output/StreamFrameSink.java`, `python/opencrafter/replay/` |
| **Replay preprocessing toggles** (master switch + individual toggles for all 7 passes) | Mostly ready | `src/encoder/.../pipeline/EncodeConfig.java`, `preprocess/ReplayPreprocessor.java` |
| **Via protocol translation for replay** (auto-bridges non-26.3 recordings to protocol 777 during `encode` and `opencrafter.replay`) | Mostly ready | `src/encoder/.../translate/ProtocolNormalizer.java`, `ViaRuntime.java` |

---

## 3. What We Want vs. What Is Currently Lacking

### Gap 1 (High): `QualityFilter` & `QualityMain` Have Zero User Configuration
Every filtering rule and threshold is currently a compile-time constant in Java—users cannot adjust them via JSON, CLI flags, or Python `FilterConfig`:
- **Hardcoded session & clip rules**:
  - `MIN_SESSION = 120s` in `src/encoder/.../quality/QualityMain.java`
  - `WINDOW = 60s`, `180s` route check, `30s` idle cut, `5s` minimum fragment, quiet thresholds (`path < 0.08`, `turn < 1`), discontinuity (`corrections >= 4 || path > 150`), tick rate bounds (`600..1800` ticks/60s), spin (`>720 deg/s` or constant turn `>= 1 deg/tick`), action flood (`>= 40/s`), periodic speed autocorrelation (`0.85`), loop revisit tolerance (`1 block`, `90%`) in `src/encoder/.../quality/QualityFilter.java`.
- **Hardcoded recorder metadata / layout assumptions**:
  - `src/encoder/.../quality/PacketScan.java` hard-requires `recordingId`, `connectionId`, `bootstrapComplete`, `segmentIndex`, and `protocolVersion == 777`.
  - `QualityMain.java` derives player counts from directory structure (`Path.of(row.file).getName(0)` assuming `<root>/<playerUuid>/<file>.mcrec`).
- **What we want**:
  - A `QualityConfig` JSON schema (loadable from CLI `-Pconfig` / `--config` and exposed through Python `FilterConfig`) where all current AnarchyMC numbers are the defaults, and users can tune thresholds or enable/disable individual checks (e.g. `minSessionSeconds`, `idleCutSeconds`, `minClipSeconds`, per-rule toggles for bot/loop/spin/flood/discontinuity/tick-rate checks).
  - Graceful fallback when optional metadata (e.g. `<playerUuid>/` subdirectory or `connectionId` on standalone recordings) is absent, or a configurable strictness toggle.

### Gap 2 (Medium): `GameplayLabels` & `LabelMain` Are Hardcoded
- `src/encoder/.../quality/GameplayLabels.java` hardcodes window radii (`±4s` classification window, `±5s` context fill), movement/digging/placement/combat thresholds (`0.5b`, `4b` net, `12b` path, `8b` dig displacement), and requires `offset % SECOND == 0` filter-aligned clip starts.
- **What we want**:
  - A `LabelConfig` JSON schema (with current values as defaults) exposed to CLI and Python `FilterConfig` so users can tune label sensitivity/windows or turn off context fallback if they only want strict evidence spans.

### Gap 3 (Medium): Optional Via Translation Across the Entire Pipeline
- Replay (`EncodeMain` and Python `ReplayWorker`) already translates non-26.3 recordings automatically via `ProtocolNormalizer`, **but**:
  1. `QualityMain` / `LabelMain` (`PacketScan.java`) hard-reject `protocolVersion != 777` (`unsupported_protocol`). External users with non-26.3 `.mcrec` datasets cannot filter or label them unless they pre-translate first.
  2. Via behavior has no configuration surface: users cannot explicitly disable Via (strict native-only mode) or configure `MAX_FAILURE_SHARE = 0.001` (`ProtocolNormalizer.java`).
- **What we want**:
  - Explicit Via config options (`via.enabled`, `via.maxFailureShare`, cache directory) in both `EncodeConfig` / Python `ReplayConfig`.
  - Optional Via normalization in `filterRecordings` / `labelRecordings` (or a dedicated `normalizeRecordings` step wired into `FilterConfig`) so non-26.3 `.mcrec` archives can optionally go through the full filter → label → replay pipeline.

### Gap 4 (High for External Adoption): Distribution Depends on a Gradle Loom Dev Checkout
- Currently, running `./gradlew encode` or Python `opencrafter.replay` requires cloning the repo, having JDK 25 + Gradle, and running `./gradlew encoderWorkerLaunch` to produce `build/encoder/worker-launch.json` pointing into `.gradle/loom-cache/` and `~/.gradle/caches/` (`build.gradle.kts`, `python/opencrafter/replay/runtime.py`).
- **What we want**:
  - A clean, documented non-dev distribution path so external users who `pip install opencrafter` do not need to check out and build the Gradle Loom workspace: e.g., publishing an `open-crafter-encoder` release artifact / bundle (or a CLI/Python bootstrapper that launches against a standard Fabric 26.3 Minecraft installation + released `open-crafter` + `open-crafter-encoder` jars without Loom).

### Gap 5 (Low): Minor Hardcoded Constants in `Preprocess`
- All 7 preprocessing passes already have boolean toggles in `EncodeConfig.Preprocess` / `PreprocessConfig`, which covers most needs.
- A few internal limits are still fixed constants: `MAX_DIG_REACH_SQ = 100.0` (`OutOfWorldDigFilter.java`), `MAX_LOOKAHEAD_TICKS = 20` (`RotationMerger.java`), `MIN_WORLD_Y = -64` / `MAX_WORLD_Y = 320` (`SlotPruner.java`—note custom-height worlds/dimensions may differ).
- **What we want**:
  - Re-evaluate whether exposing key numeric parameters (e.g. `maxDigReach`, `rotationLookaheadTicks`, `teleportSnapDistance`) in `EncodeConfig.Preprocess` is worthwhile while keeping defaults unchanged, and pull world Y bounds dynamically from dimension height where possible.

---

## 4. Constraints & Re-evaluation Notes for the Next Agent

Before implementing, verify and preserve these repository invariants (`AGENTS.md`):
1. **Encoder isolation**: Never move encoder code or encoder-only dependencies (ViaVersion, ViaBackwards, ViaLoader, `zstd-jni`) into `src/main`. The shipped gameplay mod jar must remain clean.
2. **Backend & shader compatibility**: Everything must continue working on both **OpenGL and Vulkan** and **with and without Iris**.
3. **Backward compatibility**: Existing `encoder.json` files, `clips.jsonl`, `labels.jsonl.gz`, `episode.json`, and `opencrafter.episode.Episode` must continue working unchanged; all new config fields must default to our current tuned AnarchyMC behavior when omitted.
4. **Python packaging**: Keep `version = "0.0.0"` in `python/pyproject.toml` and keep `opencrafter`'s core dependencies minimal (`msgpack`, `numpy`).
5. **Re-evaluation**: Audit each gap above against current `HEAD` before designing—especially `QualityFilter` / `PacketScan` caching (ensure changing filter thresholds invalidates or bypasses stale decisions while still reusing expensive packet scans in `PacketScan`'s `.json.gz` cache, since `PacketScan` caches raw `Activity`, not `QualityFilter` decisions!).
