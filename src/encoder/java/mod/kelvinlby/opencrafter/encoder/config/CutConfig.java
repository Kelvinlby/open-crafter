package mod.kelvinlby.opencrafter.encoder.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Configuration for in-place clip cutting ({@code cutRecordings} / {@code CutMain}).
 * Any omitted field keeps its safe default.
 */
public final class CutConfig {
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

	/** Verbatim lead-in before each clip start (warms TickSchedule, lookahead, shaders, animations). */
	public double prerollSeconds = 2.0;
	/** Verbatim lead-out after each clip end (covers lookahead passes like RotationMerger / SlotPruner). */
	public double postrollSeconds = 2.0;
	/** Default server TPS used to craft timemarks and age tick-based state when no TickingState packet is present. */
	public double defaultTps = 20.0;
	/** Read back and verify every written clip before deleting the original recording. */
	public boolean verifyOutput = true;
	/** When a packets root directory is given, delete finalized recordings that have zero clips in clips.jsonl. */
	public boolean pruneZeroClipRecordings = true;
	/** Optional ViaVersion protocol translation for non-26.3 recordings before cutting. */
	public ViaConfig via = new ViaConfig();

	public static CutConfig load(Path file) throws IOException {
		CutConfig config = GSON.fromJson(Files.readString(file), CutConfig.class);
		return (config == null ? new CutConfig() : config).validated();
	}

	public String toJson() {
		return GSON.toJson(this);
	}

	public CutConfig validated() {
		if (!Double.isFinite(prerollSeconds) || prerollSeconds < 0 || prerollSeconds > 300) {
			throw new IllegalArgumentException("prerollSeconds must be in [0, 300], got " + prerollSeconds);
		}
		if (!Double.isFinite(postrollSeconds) || postrollSeconds < 0 || postrollSeconds > 300) {
			throw new IllegalArgumentException("postrollSeconds must be in [0, 300], got " + postrollSeconds);
		}
		if (!Double.isFinite(defaultTps) || defaultTps <= 0 || defaultTps > 1000) {
			throw new IllegalArgumentException("defaultTps must be in (0, 1000], got " + defaultTps);
		}
		if (via == null) {
			via = new ViaConfig();
		}
		via.validated();
		return this;
	}

	public long prerollMicros() {
		return Math.round(prerollSeconds * 1_000_000.0);
	}

	public long postrollMicros() {
		return Math.round(postrollSeconds * 1_000_000.0);
	}
}
