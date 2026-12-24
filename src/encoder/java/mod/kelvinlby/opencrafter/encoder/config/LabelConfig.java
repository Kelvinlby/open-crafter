package mod.kelvinlby.opencrafter.encoder.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Configuration for weak-supervision gameplay labeling ({@code labelRecordings}).
 * Every default preserves the existing production thresholds verbatim.
 */
public final class LabelConfig {
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

	public int windowRadiusSeconds = 4;
	public int contextRadiusSeconds = 5;
	public boolean enableContextFallback = true;
	public boolean enableClipPriorFallback = true;
	public boolean requireSecondAlignedClips = false;

	public double movementStepBlocks = 0.5;
	public double travelNetBlocks = 4.0;
	public double travelPathBlocks = 12.0;
	public double digMaxNetBlocks = 8.0;
	public double slightMotionBlocks = 1.0;

	public long placementConfirmMicros = 500_000;
	public int minWorldY = -64;
	public int maxWorldY = 320;

	public ViaConfig via = new ViaConfig();

	public static LabelConfig load(Path file) throws IOException {
		LabelConfig config = GSON.fromJson(Files.readString(file), LabelConfig.class);
		return (config == null ? new LabelConfig() : config).validated();
	}

	public static LabelConfig fromJson(String json) {
		LabelConfig config = GSON.fromJson(json, LabelConfig.class);
		return (config == null ? new LabelConfig() : config).validated();
	}

	public String toJson() {
		return GSON.toJson(this);
	}

	public LabelConfig validated() {
		if (windowRadiusSeconds < 0) {
			throw new IllegalArgumentException("windowRadiusSeconds must be >= 0");
		}
		if (contextRadiusSeconds < 0) {
			throw new IllegalArgumentException("contextRadiusSeconds must be >= 0");
		}
		if (!Double.isFinite(movementStepBlocks) || movementStepBlocks < 0.0) {
			throw new IllegalArgumentException("movementStepBlocks must be finite and >= 0");
		}
		if (!Double.isFinite(travelNetBlocks) || travelNetBlocks < 0.0) {
			throw new IllegalArgumentException("travelNetBlocks must be finite and >= 0");
		}
		if (!Double.isFinite(travelPathBlocks) || travelPathBlocks < 0.0) {
			throw new IllegalArgumentException("travelPathBlocks must be finite and >= 0");
		}
		if (!Double.isFinite(digMaxNetBlocks) || digMaxNetBlocks < 0.0) {
			throw new IllegalArgumentException("digMaxNetBlocks must be finite and >= 0");
		}
		if (!Double.isFinite(slightMotionBlocks) || slightMotionBlocks < 0.0) {
			throw new IllegalArgumentException("slightMotionBlocks must be finite and >= 0");
		}
		if (placementConfirmMicros < 0) {
			throw new IllegalArgumentException("placementConfirmMicros must be >= 0");
		}
		if (minWorldY > maxWorldY) {
			throw new IllegalArgumentException("minWorldY must be <= maxWorldY");
		}
		if (via == null) {
			via = new ViaConfig();
		}
		via.validated();
		return this;
	}
}
