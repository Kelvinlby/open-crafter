package mod.kelvinlby.opencrafter.encoder.client;

import mod.kelvinlby.opencrafter.encoder.config.Job;
import mod.kelvinlby.opencrafter.encoder.format.McrecHeader;
import mod.kelvinlby.opencrafter.encoder.output.FrameSink;
import net.minecraft.client.Minecraft;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.util.List;
import java.util.Map;

/** Abstracts disk episode writing vs. persistent streaming output for {@link ReplaySession}. */
interface ReplayOutput {
	boolean isStreaming();

	boolean isCancelRequested();

	FrameSink openSink(Job job, McrecHeader header) throws IOException;

	void finishPlaying(Job job, McrecHeader header, @Nullable FrameSink sink, ReplayStats stats,
					   Map<String, Long> preprocessStats, long s2cDecodeErrors, long c2sDecodeErrors,
					   long gaps, List<String> warnings, Runnable closeFeed, Minecraft minecraft,
					   VirtualClock clock, Runnable clearCurrent);

	void finishCancelledLoading(Job job, ReplayStats stats, Map<String, Long> preprocessStats,
								long s2cDecodeErrors, long c2sDecodeErrors, long gaps, List<String> warnings,
								Runnable closeFeed, Minecraft minecraft, VirtualClock clock, Runnable clearCurrent);

	void abortWithError(Job job, Throwable error, @Nullable FrameSink sink, Runnable closeFeed,
						Minecraft minecraft, VirtualClock clock, Runnable clearCurrent);
}
