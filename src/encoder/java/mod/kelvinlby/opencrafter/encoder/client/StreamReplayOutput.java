package mod.kelvinlby.opencrafter.encoder.client;

import mod.kelvinlby.opencrafter.encoder.EncoderLog;
import mod.kelvinlby.opencrafter.encoder.config.Job;
import mod.kelvinlby.opencrafter.encoder.format.McrecHeader;
import mod.kelvinlby.opencrafter.encoder.output.FrameSink;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.TitleScreen;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.util.List;
import java.util.Map;

/** Persistent socket-backed output for on-the-fly streaming replay workers. */
final class StreamReplayOutput implements ReplayOutput {
	private final StreamDaemon daemon;

	StreamReplayOutput(StreamDaemon daemon) {
		this.daemon = daemon;
	}

	@Override
	public boolean isStreaming() {
		return true;
	}

	@Override
	public boolean isCancelRequested() {
		return daemon.isCancelRequested();
	}

	@Override
	public FrameSink openSink(Job job, McrecHeader header) throws IOException {
		daemon.sendEpisodeStart(job, header);
		return daemon.openSink(false);
	}

	@Override
	public void finishPlaying(Job job, McrecHeader header, @Nullable FrameSink sink, ReplayStats stats,
							  Map<String, Long> preprocessStats, long s2cDecodeErrors, long c2sDecodeErrors,
							  long gaps, List<String> warnings, Runnable closeFeed, Minecraft minecraft,
							  VirtualClock clock, Runnable clearCurrent) {
		boolean cancelled = daemon.isCancelRequested() || (sink != null && sink.cancelled());
		long written = 0;
		try {
			daemon.clearActiveSink();
			if (sink != null) {
				sink.close();
				written = sink.written();
			}
			if (!cancelled) {
				if (written == 0) {
					throw new IOException("No frames in the requested capture interval");
				}
				if (written != stats.framesCaptured()) {
					throw new IOException("Streamed " + written + " of " + stats.framesCaptured() + " frames");
				}
			}
			daemon.sendEpisodeEnd(job, written, cancelled, stats, preprocessStats, s2cDecodeErrors, c2sDecodeErrors, gaps, warnings);
			EncoderLog.LOGGER.info("Streamed {} done: {} frames (cancelled={})", job.name(), written, cancelled);
		} catch (IOException e) {
			daemon.sendJobError(job.name(), e, false);
		} finally {
			closeFeed.run();
			leaveStreamingWorld(minecraft, clock, clearCurrent);
		}
	}

	@Override
	public void finishCancelledLoading(Job job, ReplayStats stats, Map<String, Long> preprocessStats,
									   long s2cDecodeErrors, long c2sDecodeErrors, long gaps, List<String> warnings,
									   Runnable closeFeed, Minecraft minecraft, VirtualClock clock, Runnable clearCurrent) {
		try {
			closeFeed.run();
			daemon.sendEpisodeEnd(job, 0, true, stats, preprocessStats, s2cDecodeErrors, c2sDecodeErrors, gaps, warnings);
		} catch (IOException e) {
			EncoderLog.LOGGER.warn("Error while cancelling loading for {}", job.name(), e);
		} finally {
			leaveStreamingWorld(minecraft, clock, clearCurrent);
		}
	}

	@Override
	public void abortWithError(Job job, Throwable error, @Nullable FrameSink sink, Runnable closeFeed,
							   Minecraft minecraft, VirtualClock clock, Runnable clearCurrent) {
		daemon.clearActiveSink();
		if (sink != null) {
			try {
				sink.close();
			} catch (IOException ignored) {
			}
		}
		closeFeed.run();
		EncoderLog.LOGGER.warn("Streamed replay {} failed: {}", job.name(), error.getMessage(), error);
		daemon.sendJobError(job.name(), error, false);
		leaveStreamingWorld(minecraft, clock, clearCurrent);
	}

	private void leaveStreamingWorld(Minecraft minecraft, VirtualClock clock, Runnable clearCurrent) {
		daemon.clearCancel();
		clock.unfreeze();
		clearCurrent.run();
		if (daemon.shouldShutdown()) {
			daemon.close();
			minecraft.stop();
		} else {
			minecraft.disconnect(new TitleScreen(), false);
		}
	}
}
