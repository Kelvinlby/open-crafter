package mod.kelvinlby.opencrafter.encoder.client;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.mojang.blaze3d.systems.RenderSystem;
import mod.kelvinlby.opencrafter.encoder.EncoderLog;
import mod.kelvinlby.opencrafter.encoder.format.McrecHeader;
import mod.kelvinlby.opencrafter.encoder.output.StreamFrameSink;
import mod.kelvinlby.opencrafter.encoder.output.StreamProtocol;
import mod.kelvinlby.opencrafter.encoder.pipeline.Job;
import net.minecraft.SharedConstants;
import net.minecraft.client.Minecraft;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.nio.channels.SocketChannel;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;

/**
 * Persistent connection from a streaming replay worker to its local Python consumer.
 *
 * <p>A background reader receives {@link StreamProtocol#MSG_START_JOB}, {@link StreamProtocol#MSG_CANCEL_JOB}
 * and {@link StreamProtocol#MSG_SHUTDOWN} while the main thread and {@link StreamFrameSink} emit
 * {@code READY}, {@code EPISODE_START}, {@code FRAME}, {@code EPISODE_END} and {@code JOB_ERROR}.
 */
final class StreamDaemon implements AutoCloseable {
	private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().serializeSpecialFloatingPointValues().create();

	private final SocketChannel channel;
	private final BlockingQueue<Job> pendingJobs = new ArrayBlockingQueue<>(4);
	private final Thread reader;
	private volatile @Nullable StreamFrameSink activeSink;
	private volatile boolean cancelRequested;
	private volatile boolean shutdownRequested;
	private volatile boolean disconnected;

	private StreamDaemon(SocketChannel channel) throws IOException {
		this.channel = channel;
		StreamProtocol.writeHandshake(channel);
		this.reader = Thread.ofPlatform().name("open-crafter-stream-control").daemon().start(this::readLoop);
	}

	static StreamDaemon connect(String endpoint) throws IOException {
		return new StreamDaemon(StreamProtocol.connect(endpoint));
	}

	void sendReady(Minecraft minecraft) throws IOException {
		var device = RenderSystem.getDevice().getDeviceInfo();
		var window = minecraft.getWindow();
		JsonObject ready = new JsonObject();
		ready.addProperty("renderer", device.name());
		ready.addProperty("graphics_backend", device.backendName());
		ready.addProperty("width", window.getWidth());
		ready.addProperty("height", window.getHeight());
		ready.addProperty("minecraft_version", SharedConstants.getCurrentVersion().name());
		StreamProtocol.writeJson(channel, StreamProtocol.MSG_READY, ready);
	}

	@Nullable Job pollJob() {
		return pendingJobs.poll();
	}

	boolean shouldShutdown() {
		return shutdownRequested || disconnected;
	}

	boolean isCancelRequested() {
		return cancelRequested || disconnected;
	}

	void clearCancel() {
		cancelRequested = false;
	}

	StreamFrameSink openSink(boolean rgbAlpha) {
		StreamFrameSink sink = new StreamFrameSink(channel, rgbAlpha);
		activeSink = sink;
		if (cancelRequested || disconnected) {
			sink.cancel();
		}
		return sink;
	}

	void clearActiveSink() {
		activeSink = null;
	}

	void sendEpisodeStart(Job job, McrecHeader header) throws IOException {
		JsonObject start = new JsonObject();
		start.addProperty("format", "open-crafter-stream/1");
		start.addProperty("name", job.name());
		start.addProperty("source", job.source());
		start.add("recording", EpisodeSummary.recordingInfo(header));
		if (job.clip() != null) {
			start.add("clip", GSON.toJsonTree(job.clip()));
		}
		start.addProperty("replayed_with", SharedConstants.getCurrentVersion().name());
		var device = RenderSystem.getDevice().getDeviceInfo();
		start.addProperty("renderer", device.name());
		start.addProperty("graphics_backend", device.backendName());
		start.add("config", GSON.toJsonTree(job.config()));
		StreamProtocol.writeJson(channel, StreamProtocol.MSG_EPISODE_START, start);
	}

	void sendEpisodeEnd(Job job, long frames, boolean cancelled, ReplayStats stats, Map<String, Long> preprocessStats,
						long s2cDecodeErrors, long c2sDecodeErrors, long gaps, List<String> warnings) throws IOException {
		JsonObject end = new JsonObject();
		end.addProperty("name", job.name());
		end.addProperty("frames", frames);
		end.addProperty("cancelled", cancelled);
		end.add("stats", GSON.toJsonTree(stats.toMap()));
		end.add("preprocess", GSON.toJsonTree(preprocessStats));
		JsonObject problems = new JsonObject();
		problems.addProperty("s2c_decode_errors", s2cDecodeErrors);
		problems.addProperty("c2s_decode_errors", c2sDecodeErrors);
		problems.addProperty("recording_gaps", gaps);
		problems.add("recording_warnings", GSON.toJsonTree(warnings));
		end.add("problems", problems);
		StreamProtocol.writeJson(channel, StreamProtocol.MSG_EPISODE_END, end);
	}

	void sendJobError(String name, Throwable error, boolean fatal) {
		if (disconnected) {
			return;
		}
		JsonObject msg = new JsonObject();
		msg.addProperty("name", name);
		msg.addProperty("error", describe(error));
		msg.addProperty("fatal", fatal);
		try {
			StreamProtocol.writeJson(channel, StreamProtocol.MSG_JOB_ERROR, msg);
		} catch (IOException e) {
			disconnected = true;
			EncoderLog.LOGGER.warn("Could not deliver job error to stream consumer", e);
		}
	}

	@Override
	public void close() {
		disconnected = true;
		StreamFrameSink sink = activeSink;
		if (sink != null) {
			sink.cancel();
		}
		try {
			channel.close();
		} catch (IOException ignored) {
		}
		reader.interrupt();
	}

	private void readLoop() {
		try {
			while (!shutdownRequested && channel.isOpen()) {
				StreamProtocol.Message message = StreamProtocol.readMessage(channel);
				if (message == null) {
					break;
				}
				switch (message.type()) {
					case StreamProtocol.MSG_START_JOB -> {
						cancelRequested = false;
						Job job = Job.fromJson(message.payloadText());
						job.config().validated();
						pendingJobs.put(job);
					}
					case StreamProtocol.MSG_CANCEL_JOB -> {
						cancelRequested = true;
						StreamFrameSink sink = activeSink;
						if (sink != null) {
							sink.cancel();
						}
					}
					case StreamProtocol.MSG_SHUTDOWN -> {
						shutdownRequested = true;
						cancelRequested = true;
						StreamFrameSink sink = activeSink;
						if (sink != null) {
							sink.cancel();
						}
						return;
					}
					default -> EncoderLog.LOGGER.warn("Ignoring unknown stream control message type {}", message.type());
				}
			}
		} catch (IOException e) {
			if (!shutdownRequested && !disconnected) {
				EncoderLog.LOGGER.info("Stream consumer disconnected ({})", e.getMessage());
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		} catch (RuntimeException e) {
			EncoderLog.LOGGER.error("Invalid stream control message", e);
		} finally {
			disconnected = true;
			cancelRequested = true;
			StreamFrameSink sink = activeSink;
			if (sink != null) {
				sink.cancel();
			}
		}
	}

	private static String describe(Throwable error) {
		Throwable root = error;
		while (root.getCause() != null && root.getCause() != root) {
			root = root.getCause();
		}
		String message = root.getMessage();
		return message == null || message.isBlank() ? root.getClass().getSimpleName() : root.getClass().getSimpleName() + ": " + message;
	}
}
