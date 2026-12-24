package mod.kelvinlby.opencrafter.encoder.pipeline;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import mod.kelvinlby.opencrafter.encoder.format.RecordingClip;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * One recording for one worker: the native-protocol recording to replay and where its episode goes.
 *
 * @param name      episode name (the recording's base name)
 * @param recording recording in the native protocol (the original, or its translated copy)
 * @param source    the recording as given, for provenance
 * @param output    episode directory to write
 * @param config    capture settings
 * @param clip      optional selection on the original connection clock
 */
public record Job(String name, String recording, String source, String output, EncodeConfig config, @Nullable RecordingClip clip) {
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
	/** System property naming the job file of a worker client. */
	public static final String PROPERTY = "opencrafter.encoder.job";
	/** System property naming a streaming daemon socket ({@code unix:<path>} or {@code tcp:<host>:<port>}). */
	public static final String STREAM_PROPERTY = "opencrafter.encoder.stream";
	/** Optional JSON config file providing initial worker window/device settings in streaming mode. */
	public static final String STREAM_CONFIG_PROPERTY = "opencrafter.encoder.streamConfig";

	public static Job read(Path file) throws IOException {
		return fromJson(Files.readString(file));
	}

	public static Job fromJson(String json) {
		return GSON.fromJson(json, Job.class);
	}

	public void write(Path file) throws IOException {
		Files.createDirectories(file.toAbsolutePath().getParent());
		Files.writeString(file, GSON.toJson(this));
	}

	public Path recordingPath() {
		return Path.of(recording);
	}

	public Path outputPath() {
		return Path.of(output);
	}
}
