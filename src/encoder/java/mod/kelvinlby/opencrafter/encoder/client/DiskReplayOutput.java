package mod.kelvinlby.opencrafter.encoder.client;

import mod.kelvinlby.opencrafter.encoder.EncoderLog;
import mod.kelvinlby.opencrafter.encoder.config.Job;
import mod.kelvinlby.opencrafter.encoder.format.McrecHeader;
import mod.kelvinlby.opencrafter.encoder.output.EpisodeWriter;
import mod.kelvinlby.opencrafter.encoder.output.FrameSink;
import net.minecraft.client.Minecraft;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.util.List;
import java.util.Map;

/** Single-job offline episode output written to disk ({@code episode.json} + streams). */
final class DiskReplayOutput implements ReplayOutput {
	@Override
	public boolean isStreaming() {
		return false;
	}

	@Override
	public boolean isCancelRequested() {
		return false;
	}

	@Override
	public FrameSink openSink(Job job, McrecHeader header) {
		return EncoderCapture.openEpisode(job);
	}

	@Override
	public void finishPlaying(Job job, McrecHeader header, @Nullable FrameSink sink, ReplayStats stats,
							  Map<String, Long> preprocessStats, long s2cDecodeErrors, long c2sDecodeErrors,
							  long gaps, List<String> warnings, Runnable closeFeed, Minecraft minecraft,
							  VirtualClock clock, Runnable clearCurrent) {
		try {
			if (sink instanceof EpisodeWriter episode) {
				episode.close();
				if (episode.written() == 0) {
					throw new IOException("No frames in the requested capture interval");
				}
				if (episode.written() != stats.framesCaptured()) {
					throw new IOException("Wrote " + episode.written() + " of " + stats.framesCaptured() + " frames");
				}
				EpisodeSummary.write(job, header, stats, preprocessStats, s2cDecodeErrors, c2sDecodeErrors, gaps, warnings, episode);
				EncoderLog.LOGGER.info("Preprocess stats for {}: {}", job.name(), preprocessStats);
			}
			closeFeed.run();
		} catch (IOException e) {
			throw new ReplayException("Could not finish the episode", e);
		}
		EncoderLog.LOGGER.info("Episode {} done: {} frames", job.name(), stats.framesCaptured());
		clearCurrent.run();
		minecraft.stop();
	}

	@Override
	public void finishCancelledLoading(Job job, ReplayStats stats, Map<String, Long> preprocessStats,
									   long s2cDecodeErrors, long c2sDecodeErrors, long gaps, List<String> warnings,
									   Runnable closeFeed, Minecraft minecraft, VirtualClock clock, Runnable clearCurrent) {
		closeFeed.run();
		clearCurrent.run();
		minecraft.stop();
	}

	@Override
	public void abortWithError(Job job, Throwable error, @Nullable FrameSink sink, Runnable closeFeed,
							   Minecraft minecraft, VirtualClock clock, Runnable clearCurrent) {
		if (sink != null) {
			try {
				sink.close();
			} catch (IOException ignored) {
			}
		}
		closeFeed.run();
		EncoderLog.LOGGER.warn("Replay {} failed: {}", job.name(), error.getMessage(), error);
		clearCurrent.run();
		minecraft.stop();
	}
}
