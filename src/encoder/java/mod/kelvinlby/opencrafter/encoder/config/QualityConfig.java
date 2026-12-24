package mod.kelvinlby.opencrafter.encoder.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Configuration for the packet-level gameplay quality filter ({@code filterRecordings}).
 * Every default matches the production AnarchyMC / reed quality-filter settings verbatim.
 */
public final class QualityConfig {
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

	public int minSessionSeconds = 120;
	public int idleCutSeconds = 30;
	public int minClipSeconds = 5;
	public int windowSeconds = 60;
	public int windowStepSeconds = 5;
	public int routeWindowSeconds = 180;
	public double quietPathBlocks = 0.08;
	public double quietTurnDegrees = 1.0;
	public boolean strictMetadata = true;

	public boolean checkIdle = true;
	public boolean checkDiscontinuity = true;
	public boolean checkTickRate = true;
	public boolean checkSpin = true;
	public boolean checkActionFlood = true;
	public boolean checkPeriodicSpeed = true;
	public boolean checkLoops = true;
	public boolean checkRegularActions = true;
	public boolean checkStationaryFarming = true;

	public double maxPathPerSecond = 150.0;
	public int maxServerCorrectionsPerSecond = 4;
	public int minTicksPerWindow = 600;
	public int maxTicksPerWindow = 1800;
	public double extremeTurnDegPerSecond = 720.0;
	public double constantTurnMinDegPerTick = 1.0;
	public int actionFloodPerSecond = 40;
	public double periodicSpeedAutocorr = 0.85;
	public double loopToleranceBlocks = 1.0;
	public double loopMatchRatio = 0.90;

	public ViaConfig via = new ViaConfig();

	public static QualityConfig load(Path file) throws IOException {
		QualityConfig config = GSON.fromJson(Files.readString(file), QualityConfig.class);
		return (config == null ? new QualityConfig() : config).validated();
	}

	public static QualityConfig fromJson(String json) {
		QualityConfig config = GSON.fromJson(json, QualityConfig.class);
		return (config == null ? new QualityConfig() : config).validated();
	}

	public String toJson() {
		return GSON.toJson(this);
	}

	public QualityConfig validated() {
		if (minSessionSeconds < 0) {
			throw new IllegalArgumentException("minSessionSeconds must be >= 0");
		}
		if (idleCutSeconds < 1) {
			throw new IllegalArgumentException("idleCutSeconds must be >= 1");
		}
		if (minClipSeconds < 0) {
			throw new IllegalArgumentException("minClipSeconds must be >= 0");
		}
		if (windowSeconds < 1) {
			throw new IllegalArgumentException("windowSeconds must be >= 1");
		}
		if (windowStepSeconds < 1) {
			throw new IllegalArgumentException("windowStepSeconds must be >= 1");
		}
		if (routeWindowSeconds < 1) {
			throw new IllegalArgumentException("routeWindowSeconds must be >= 1");
		}
		if (!Double.isFinite(quietPathBlocks) || quietPathBlocks < 0.0) {
			throw new IllegalArgumentException("quietPathBlocks must be finite and >= 0");
		}
		if (!Double.isFinite(quietTurnDegrees) || quietTurnDegrees < 0.0) {
			throw new IllegalArgumentException("quietTurnDegrees must be finite and >= 0");
		}
		if (!Double.isFinite(maxPathPerSecond) || maxPathPerSecond <= 0.0) {
			throw new IllegalArgumentException("maxPathPerSecond must be finite and > 0");
		}
		if (maxServerCorrectionsPerSecond < 1) {
			throw new IllegalArgumentException("maxServerCorrectionsPerSecond must be >= 1");
		}
		if (minTicksPerWindow < 0 || maxTicksPerWindow < minTicksPerWindow) {
			throw new IllegalArgumentException("Invalid tick rate bounds [" + minTicksPerWindow + ", " + maxTicksPerWindow + "]");
		}
		if (!Double.isFinite(extremeTurnDegPerSecond) || extremeTurnDegPerSecond <= 0.0) {
			throw new IllegalArgumentException("extremeTurnDegPerSecond must be finite and > 0");
		}
		if (!Double.isFinite(constantTurnMinDegPerTick) || constantTurnMinDegPerTick <= 0.0) {
			throw new IllegalArgumentException("constantTurnMinDegPerTick must be finite and > 0");
		}
		if (actionFloodPerSecond < 1) {
			throw new IllegalArgumentException("actionFloodPerSecond must be >= 1");
		}
		if (!Double.isFinite(periodicSpeedAutocorr) || periodicSpeedAutocorr <= 0.0 || periodicSpeedAutocorr > 1.0) {
			throw new IllegalArgumentException("periodicSpeedAutocorr must be in (0, 1]");
		}
		if (!Double.isFinite(loopToleranceBlocks) || loopToleranceBlocks < 0.0) {
			throw new IllegalArgumentException("loopToleranceBlocks must be finite and >= 0");
		}
		if (!Double.isFinite(loopMatchRatio) || loopMatchRatio <= 0.0 || loopMatchRatio > 1.0) {
			throw new IllegalArgumentException("loopMatchRatio must be in (0, 1]");
		}
		if (via == null) {
			via = new ViaConfig();
		}
		via.validated();
		return this;
	}
}
