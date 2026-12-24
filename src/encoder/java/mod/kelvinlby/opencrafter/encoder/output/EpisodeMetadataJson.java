package mod.kelvinlby.opencrafter.encoder.output;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import mod.kelvinlby.opencrafter.encoder.config.Job;
import mod.kelvinlby.opencrafter.encoder.format.McrecHeader;

import java.util.List;
import java.util.Map;

/**
 * Shared JSON builder for disk episode summaries ({@code episode.json}) and streaming protocol
 * {@code EPISODE_START} / {@code EPISODE_END} messages.
 */
public final class EpisodeMetadataJson {
	private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().serializeSpecialFloatingPointValues().create();
	private static final Gson PRETTY = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().serializeSpecialFloatingPointValues().create();

	private static final String[] RECORDING_KEYS = {
		"playerName", "playerUuid", "minecraftVersion", "serverBrand", "sessionId", "sessionStartEpochMillis",
		"recordingId", "connectionId", "startReason", "translatedFrom"
	};

	private EpisodeMetadataJson() {
	}

	public static JsonObject recordingInfo(McrecHeader header) {
		JsonObject info = new JsonObject();
		for (String key : RECORDING_KEYS) {
			JsonElement value = header.json().get(key);
			if (value != null) {
				info.add(key, value);
			}
		}
		return info;
	}

	public static JsonObject problems(long s2cDecodeErrors, long c2sDecodeErrors, long gaps, List<String> warnings) {
		JsonObject problems = new JsonObject();
		problems.addProperty("s2c_decode_errors", s2cDecodeErrors);
		problems.addProperty("c2s_decode_errors", c2sDecodeErrors);
		problems.addProperty("recording_gaps", gaps);
		problems.add("recording_warnings", GSON.toJsonTree(warnings));
		return problems;
	}

	public static JsonObject episodeHeader(String format, Job job, McrecHeader header,
										   String replayedWith, String renderer, String graphicsBackend) {
		JsonObject obj = new JsonObject();
		obj.addProperty("format", format);
		obj.addProperty("name", job.name());
		obj.addProperty("source", job.source());
		obj.add("recording", recordingInfo(header));
		if (job.clip() != null) {
			obj.add("clip", GSON.toJsonTree(job.clip()));
		}
		obj.addProperty("replayed_with", replayedWith);
		obj.addProperty("renderer", renderer);
		obj.addProperty("graphics_backend", graphicsBackend);
		obj.add("config", GSON.toJsonTree(job.config()));
		return obj;
	}

	public static JsonObject episodeEnd(Job job, long frames, boolean cancelled, Map<String, Object> stats,
										Map<String, Long> preprocessStats, long s2cDecodeErrors, long c2sDecodeErrors,
										long gaps, List<String> warnings) {
		JsonObject end = new JsonObject();
		end.addProperty("name", job.name());
		end.addProperty("frames", frames);
		end.addProperty("cancelled", cancelled);
		end.add("stats", GSON.toJsonTree(stats));
		end.add("preprocess", GSON.toJsonTree(preprocessStats));
		end.add("problems", problems(s2cDecodeErrors, c2sDecodeErrors, gaps, warnings));
		return end;
	}

	public static JsonObject episodeSummary(Job job, McrecHeader header, String replayedWith, String renderer,
											String graphicsBackend, Map<String, Object> stats,
											Map<String, Long> preprocessStats, long s2cDecodeErrors,
											long c2sDecodeErrors, long gaps, List<String> warnings,
											Map<String, Long> files) {
		JsonObject summary = episodeHeader("open-crafter-episode/1", job, header, replayedWith, renderer, graphicsBackend);
		summary.add("stats", GSON.toJsonTree(stats));
		summary.add("preprocess", GSON.toJsonTree(preprocessStats));
		summary.add("problems", problems(s2cDecodeErrors, c2sDecodeErrors, gaps, warnings));
		summary.add("files", GSON.toJsonTree(files));
		return summary;
	}

	public static String toPrettyJson(JsonObject object) {
		return PRETTY.toJson(object);
	}
}
