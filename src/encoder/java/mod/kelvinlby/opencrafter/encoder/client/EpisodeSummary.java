package mod.kelvinlby.opencrafter.encoder.client;

import com.google.gson.JsonObject;
import com.mojang.blaze3d.systems.RenderSystem;
import mod.kelvinlby.opencrafter.encoder.config.Job;
import mod.kelvinlby.opencrafter.encoder.format.AtomicFiles;
import mod.kelvinlby.opencrafter.encoder.format.McrecHeader;
import mod.kelvinlby.opencrafter.encoder.output.EpisodeMetadataJson;
import mod.kelvinlby.opencrafter.encoder.output.EpisodeWriter;
import net.minecraft.SharedConstants;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/** {@code episode.json}: what was replayed, how, and what came out. Written last, so its presence means the episode is complete. */
final class EpisodeSummary {
	static final String FILE = "episode.json";

	private EpisodeSummary() {
	}

	static void write(Job job, McrecHeader header, ReplayStats stats, Map<String, Long> preprocessStats,
					  long s2cDecodeErrors, long c2sDecodeErrors, long gaps,
					  List<String> warnings, EpisodeWriter episode)
		throws IOException {
		var device = RenderSystem.getDevice().getDeviceInfo();
		JsonObject summary = EpisodeMetadataJson.episodeSummary(
			job, header, SharedConstants.getCurrentVersion().name(), device.name(), device.backendName(),
			stats.toMap(), preprocessStats, s2cDecodeErrors, c2sDecodeErrors, gaps, warnings, episode.storedBytes());
		Path target = job.outputPath().resolve(FILE);
		Path temp = target.resolveSibling(FILE + ".tmp");
		try {
			Files.writeString(temp, EpisodeMetadataJson.toPrettyJson(summary));
			AtomicFiles.moveReplacing(temp, target);
		} finally {
			Files.deleteIfExists(temp);
		}
	}
}
