package mod.kelvinlby.opencrafter.encoder.client;

import mod.kelvinlby.opencrafter.encoder.EncoderLog;
import mod.kelvinlby.opencrafter.encoder.pipeline.EncodeConfig;
import mod.kelvinlby.opencrafter.encoder.pipeline.Job;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.TitleScreen;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Path;

/**
 * Entrypoint of a worker client. Inert unless started with either:
 * <ul>
 *   <li>{@value Job#PROPERTY}: single-job offline encoding (replays one recording to disk and exits), or</li>
 *   <li>{@value Job#STREAM_PROPERTY}: persistent streaming daemon (connects to a local socket and
 *   streams raw frames on the fly across multiple recordings without restarting Minecraft).</li>
 * </ul>
 */
public final class EncoderClient implements ClientModInitializer {
	private static final long IDLE_POLL_MILLIS = 15;

	private static final VirtualClock CLOCK = new VirtualClock();
	private @Nullable Job job;
	private @Nullable String streamEndpoint;
	private @Nullable EncodeConfig streamInitConfig;
	private @Nullable StreamDaemon daemon;
	private boolean needsReadySignal;

	@Override
	public void onInitializeClient() {
		String jobFile = System.getProperty(Job.PROPERTY);
		if (jobFile != null) {
			try {
				job = Job.read(Path.of(jobFile));
			} catch (IOException e) {
				ReplayHooks.fail(e);
				return;
			}
			ClientTickEvents.END_CLIENT_TICK.register(this::startOnTitleScreen);
			EncoderLog.LOGGER.info("Encoder worker for {}", job.name());
			return;
		}
		String endpoint = System.getProperty(Job.STREAM_PROPERTY);
		if (endpoint != null) {
			streamEndpoint = endpoint;
			String configFile = System.getProperty(Job.STREAM_CONFIG_PROPERTY);
			try {
				streamInitConfig = configFile != null ? EncodeConfig.load(Path.of(configFile)) : new EncodeConfig();
			} catch (IOException e) {
				ReplayHooks.fail(e);
				return;
			}
			ClientTickEvents.END_CLIENT_TICK.register(this::tickStreamDaemon);
			EncoderLog.LOGGER.info("Streaming encoder worker connecting to {}", endpoint);
		}
	}

	private void startOnTitleScreen(Minecraft minecraft) {
		Job pending = job;
		if (pending == null || !atTitleScreen(minecraft)) {
			return;
		}
		job = null;
		try {
			WorkerOptions.apply(minecraft, pending.config());
			CLOCK.install();
			ReplaySession.start(pending, minecraft, CLOCK);
		} catch (IOException | RuntimeException e) {
			ReplayHooks.fail(e);
		}
	}

	private void tickStreamDaemon(Minecraft minecraft) {
		if (ReplaySession.current() != null) {
			return;
		}
		if (daemon == null) {
			if (!atTitleScreen(minecraft) || streamEndpoint == null || streamInitConfig == null) {
				return;
			}
			try {
				WorkerOptions.apply(minecraft, streamInitConfig);
				CLOCK.install();
				daemon = StreamDaemon.connect(streamEndpoint);
				daemon.sendReady(minecraft);
				needsReadySignal = false;
			} catch (IOException | RuntimeException e) {
				ReplayHooks.fail(e);
			}
			return;
		}
		if (daemon.shouldShutdown()) {
			daemon.close();
			daemon = null;
			minecraft.stop();
			return;
		}
		if (!atTitleScreen(minecraft)) {
			return;
		}
		try {
			if (needsReadySignal) {
				daemon.sendReady(minecraft);
				needsReadySignal = false;
			}
			Job next = daemon.pollJob();
			if (next == null) {
				// Avoid spinning TitleScreen at 100% CPU while idle between jobs.
				Thread.sleep(IDLE_POLL_MILLIS);
				return;
			}
			needsReadySignal = true;
			try {
				ReplaySession.startStreaming(next, minecraft, CLOCK, daemon);
			} catch (IOException | RuntimeException e) {
				EncoderLog.LOGGER.warn("Could not start streamed job {}: {}", next.name(), e.getMessage(), e);
				daemon.sendJobError(next.name(), e, false);
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		} catch (IOException e) {
			EncoderLog.LOGGER.info("Stream daemon connection closed: {}", e.getMessage());
			daemon.close();
			daemon = null;
			minecraft.stop();
		}
	}

	private static boolean atTitleScreen(Minecraft minecraft) {
		return minecraft.gui.screen() instanceof TitleScreen && minecraft.gui.overlay() == null;
	}
}
