package mod.kelvinlby.opencrafter.encoder.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * What to capture and how to store it. Loaded from a JSON file (any key left out keeps its
 * default); every worker gets the same copy inside its job.
 */
public final class EncodeConfig {
	/** Every vision stream the encoder can store. */
	public static final List<String> STREAMS = List.of("rgb", "optical_flow", "scene_flow", "depth", "flow_occluded");
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

	/** Captured frames per second of replay time. Ticks stay at the recorded rate whatever this is. */
	public double fps = 20.0;
	/**
	 * Where in the tick each frame falls when {@link #fps} is a multiple of 20 (0 = right after the
	 * tick, i.e. the previous tick's state; 0.999 = the tick's own state). Other rates sweep through.
	 */
	public double tickPhase = 0.5;
	/** Framebuffer size in pixels. */
	public int width = 864;
	public int height = 480;
	/** Linux worker renderer: auto, discrete, integrated, cpu or a PCI address. */
	public String gpu = "auto";
	/** Use the profile setting unless a specific Minecraft backend is requested. */
	public String backend = "profile";
	/** Vision streams to capture, any of {@link #STREAMS}. */
	public List<String> streams = new ArrayList<>(List.of("rgb"));
	public Rgb rgb = new Rgb();
	/** {@code optical_flow}, in pixels; its {@code zstdLevel} also applies to {@code flow_occluded}. */
	public OpticalFlow opticalFlow = new OpticalFlow();
	/** {@code scene_flow}, in blocks (world pixels) or pixels (HUD pixels). */
	public SceneFlow sceneFlow = new SceneFlow();
	public Depth depth = new Depth();
	/** Render a frame again (without advancing time) until the visible chunks are meshed, at most this often. 0 = off. */
	public int chunkSettleFrames = 30;
	/** Skip this much replay time after the player has loaded before capturing (seconds). */
	public double startSeconds = 0.0;
	/** Stop after this much captured replay time (seconds); 0 = the whole recording. */
	public double maxSeconds = 0.0;
	/**
	 * Server packets reach the replayed client this long after the server sent them (the round trip
	 * the recorded client had). -1 = the ping stored in the recording, or 0 if it has none.
	 */
	public int s2cDelayMillis = -1;
	/** Let the recorded server push its resource packs (downloads them). */
	public boolean serverResourcePacks = false;
	/** Keep the replayed player's main hand equal to this client profile's {@code mainHand} setting instead of the recorded player's. */
	public boolean useProfileMainHand = true;
	/** Replay preprocessing options (cleaning client/bot quirks before rendering and labeling). */
	public Preprocess preprocess = new Preprocess();
	/** Optional ViaVersion/ViaBackwards protocol translation settings. */
	public ViaConfig via = new ViaConfig();

	public static final class Preprocess {
		/** Master switch for all replay preprocessing stages. */
		public boolean enabled = true;
		/** Discard idle hotbar slot switches that perform no main-hand action before switching away. */
		public boolean slotPruning = true;
		/** Cancel stationary rotation detours when the previous rotation already satisfies raycast and reach. */
		public boolean rotationMerging = true;
		/** Rewrite Grim offhand-swap airplace into direct main-hand placement without swapping. */
		public boolean offhandAirplace = true;
		/** Expand same-tick silent hotbar swaps across the next tick and snap the held item visually. */
		public boolean silentSwapExpansion = true;
		/** Drop out-of-world or impossible-reach digging packets and auto-abort abandoned digs. */
		public boolean outOfWorldDigs = true;
		/** Auto-close auto-opened inventory screens once movement, rotation, or world actions resume. */
		public boolean autoCloseInventory = true;
		/** Snap large teleports and server setbacks instead of sweeping through terrain. */
		public boolean snapTeleports = true;

		/** Maximum distance (blocks) for incoming dig packets before being dropped as impossible reach. */
		public double maxDigReachBlocks = 10.0;
		/** Maximum eye-to-block distance (blocks) before an active dig is aborted as stale. */
		public double maxActiveDigDistance = 8.0;
		/** Ticks without a punch/dig packet before an active dig is aborted as abandoned. */
		public int maxIdleDigTicks = 40;
		/** Grace ticks while dragging/carrying before force-closing an auto-opened inventory screen. */
		public int inventoryCloseGraceTicks = 20;
		/** Maximum future ticks to inspect when searching for a reversing rotation excursion. */
		public int rotationLookaheadTicks = 20;
		/** Single-tick displacement (blocks) above which player movement snaps instead of colliding across terrain. */
		public double teleportSnapDistance = 5.0;
		/** Inclusive minimum valid world Y coordinate for offline slot-pruning dig checks. */
		public int minWorldY = -64;
		/** Exclusive upper world Y coordinate for offline slot-pruning dig checks. */
		public int maxWorldY = 320;

		public boolean slotPruningEnabled() {
			return enabled && slotPruning;
		}

		public boolean rotationMergingEnabled() {
			return enabled && rotationMerging;
		}

		public boolean offhandAirplaceEnabled() {
			return enabled && offhandAirplace;
		}

		public boolean silentSwapExpansionEnabled() {
			return enabled && silentSwapExpansion;
		}

		public boolean outOfWorldDigsEnabled() {
			return enabled && outOfWorldDigs;
		}

		public boolean autoCloseInventoryEnabled() {
			return enabled && autoCloseInventory;
		}

		public boolean snapTeleportsEnabled() {
			return enabled && snapTeleports;
		}

		public Preprocess validated() {
			if (!Double.isFinite(maxDigReachBlocks) || maxDigReachBlocks <= 0.0) {
				throw new IllegalArgumentException("preprocess.maxDigReachBlocks must be finite and > 0");
			}
			if (!Double.isFinite(maxActiveDigDistance) || maxActiveDigDistance <= 0.0) {
				throw new IllegalArgumentException("preprocess.maxActiveDigDistance must be finite and > 0");
			}
			if (maxIdleDigTicks < 0) {
				throw new IllegalArgumentException("preprocess.maxIdleDigTicks must be >= 0");
			}
			if (inventoryCloseGraceTicks < 0) {
				throw new IllegalArgumentException("preprocess.inventoryCloseGraceTicks must be >= 0");
			}
			if (rotationLookaheadTicks < 1) {
				throw new IllegalArgumentException("preprocess.rotationLookaheadTicks must be >= 1");
			}
			if (!Double.isFinite(teleportSnapDistance) || teleportSnapDistance <= 0.0) {
				throw new IllegalArgumentException("preprocess.teleportSnapDistance must be finite and > 0");
			}
			if (minWorldY >= maxWorldY) {
				throw new IllegalArgumentException("preprocess.minWorldY must be < maxWorldY");
			}
			return this;
		}
	}

	public static final class Rgb {
		/**
		 * ffmpeg video encoder. {@code auto} (default): {@code hevc_nvenc} where an NVIDIA GPU can run it,
		 * otherwise {@code libx265}. Any other: {@code libsvtav1}, {@code av1_nvenc}, {@code libaom-av1},
		 * {@code libx264}, {@code ffv1} (lossless), ...
		 */
		public String encoder = "auto";
		/** Constant quality: QP for NVENC, CRF otherwise (lower is better); ignored by lossless encoders. */
		public int quality = 8;
		/** Encoder speed preset; empty = a sensible one for the encoder (NVENC p6, x265 fast, SVT-AV1 6). */
		public String preset = "";
		/**
		 * Pixel format handed to the encoder. Minecraft's pixel-art textures carry their detail in
		 * colour, so 4:2:0 alone costs about 15 dB of RGB PSNR: keep 4:4:4 ({@code yuv444p10le}) unless size
		 * matters more than colour. {@code bgr0} / {@code gbrp} store RGB as is (with {@code ffv1}: bit-exact).
		 */
		public String pixelFormat = "yuv444p10le";
		/** Container file name (extension picks the muxer). */
		public String file = "rgb.mkv";
		/** Extra ffmpeg output arguments, appended verbatim. */
		public List<String> extraArgs = new ArrayList<>();
	}

	/** A float vector stream (optical or scene flow). */
	public abstract static class FloatStream {
		/**
		 * {@code f16} (half floats), {@code f32} (exact) or {@code q16} (int16 fixed point in steps of
		 * 1/{@link #q16Scale} of the stream's unit, saturating at ±32767/{@link #q16Scale}).
		 */
		public String precision = "f16";
		public double q16Scale;
		public int zstdLevel = 3;
	}

	/** Pixels: q16 steps of 1/16 px, up to ±2048 px. */
	public static final class OpticalFlow extends FloatStream {
		public OpticalFlow() {
			q16Scale = 16.0;
		}
	}

	/** Blocks (and HUD pixels): q16 steps of 1/64, up to ±512. */
	public static final class SceneFlow extends FloatStream {
		public SceneFlow() {
			q16Scale = 64.0;
		}
	}

	/** The {@code depth} stream. Fixed point cannot hold its {@code +inf} (nothing rendered), so there is no {@code q16}. */
	public static final class Depth {
		/** {@code f16} (half floats: 11 significant bits, e.g. steps of 1/8 block at 128-256) or {@code f32} (exact). */
		public String precision = "f16";
		public int zstdLevel = 3;
	}

	public static EncodeConfig load(Path file) throws IOException {
		EncodeConfig config = GSON.fromJson(Files.readString(file), EncodeConfig.class);
		return (config == null ? new EncodeConfig() : config).validated();
	}

	/** Fails early, before any worker starts, on settings no worker could encode. */
	public EncodeConfig validated() {
		if (!List.of("profile", "opengl", "vulkan").contains(backend)) {
			throw new IllegalArgumentException("Choose profile, opengl or vulkan for the backend");
		}
		if (width <= 0 || height <= 0 || (long) width * height > Integer.MAX_VALUE / 12) {
			throw new IllegalArgumentException("Invalid capture dimensions " + width + "x" + height);
		}
		if (!Double.isFinite(fps) || fps <= 0 || frameNanos() < 1000) {
			throw new IllegalArgumentException("Invalid capture rate " + fps);
		}
		if (!Double.isFinite(startSeconds) || !Double.isFinite(maxSeconds) || startSeconds < 0 || maxSeconds < 0) {
			throw new IllegalArgumentException("Capture start and duration must be finite and non-negative");
		}
		if (streams.isEmpty() || streams.stream().distinct().count() != streams.size()) {
			throw new IllegalArgumentException("Choose at least one stream and list each stream only once");
		}
		for (String stream : streams) {
			if (!STREAMS.contains(stream)) {
				String hint = stream.equals("flow") ? " (renamed to optical_flow)" : "";
				throw new IllegalArgumentException("Unknown vision stream " + stream + hint + "; known: " + STREAMS);
			}
		}
		requirePrecision("opticalFlow", opticalFlow.precision, List.of("f16", "f32", "q16"));
		requirePrecision("sceneFlow", sceneFlow.precision, List.of("f16", "f32", "q16"));
		requirePrecision("depth", depth.precision, List.of("f16", "f32"));
		if (preprocess == null) {
			preprocess = new Preprocess();
		}
		preprocess.validated();
		if (via == null) {
			via = new ViaConfig();
		}
		via.validated();
		return this;
	}

	private static void requirePrecision(String key, String precision, List<String> allowed) {
		if (!allowed.contains(precision)) {
			throw new IllegalArgumentException("Unknown " + key + ".precision " + precision + "; one of " + allowed);
		}
	}

	public String toJson() {
		return GSON.toJson(this);
	}

	public static EncodeConfig fromJson(String json) {
		return GSON.fromJson(json, EncodeConfig.class);
	}

	public boolean wants(String stream) {
		return streams.contains(stream);
	}

	public long frameNanos() {
		return Math.round(1e9 / fps);
	}
}
