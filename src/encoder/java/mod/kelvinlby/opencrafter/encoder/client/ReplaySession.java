package mod.kelvinlby.opencrafter.encoder.client;

import mod.kelvinlby.opencrafter.encoder.EncoderLog;
import mod.kelvinlby.opencrafter.encoder.config.EncodeConfig;
import mod.kelvinlby.opencrafter.encoder.config.Job;
import mod.kelvinlby.opencrafter.encoder.format.McrecHeader;
import mod.kelvinlby.opencrafter.encoder.format.Recording;
import mod.kelvinlby.opencrafter.encoder.format.RecordingReader;
import mod.kelvinlby.opencrafter.encoder.output.FrameSink;
import mod.kelvinlby.opencrafter.encoder.preprocess.PreprocessPlan;
import mod.kelvinlby.opencrafter.encoder.preprocess.ReplayPreprocessor;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.protocol.game.ServerboundClientTickEndPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerLoadedPacket;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.MoverType;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.util.List;
import java.util.Map;

/**
 * Coordinates one replay session across its lifecycle stages ({@code LOADING -> PLAYING -> DRAINING -> FINISHED}),
 * delegating connection setup to {@link ReplayBootstrap}, tick decoding/preprocessing to {@link TickPipeline},
 * frame pacing/settling to {@link FramePacer}, and disk/stream lifecycle to {@link ReplayOutput}.
 */
public final class ReplaySession {
	private static final int DRAIN_FRAMES = 240;
	private static final long PROGRESS_FRAMES = 1200;

	private static volatile @Nullable ReplaySession current;

	private final Job job;
	private final EncodeConfig config;
	private final Minecraft minecraft;
	private final VirtualClock clock;
	private final ReplayOutput output;
	private final RecordFeed feed;
	private final McrecHeader header;
	private final ReplayConnection connection;
	private final MotionReplayer motion;
	private final ReplayLabels labels = new ReplayLabels();
	private final ReplayStats stats = new ReplayStats();
	private final ReplayBootstrap bootstrap;
	private final TickPipeline ticks;
	private final FramePacer pacer;
	private @Nullable FrameSink sink;
	private Stage stage = Stage.LOADING;
	private int drainFrames;

	private enum Stage { LOADING, PLAYING, DRAINING, FINISHED }

	private ReplaySession(Job job, Minecraft minecraft, VirtualClock clock, ReplayOutput output) throws IOException {
		this.job = job;
		this.config = job.config();
		this.minecraft = minecraft;
		this.clock = clock;
		this.output = output;
		Recording recording = Recording.open(job.recordingPath());
		PreprocessPlan preprocessPlan = PreprocessPlan.analyze(recording, config.preprocess);
		int tickEndId = C2SDecoder.playId(ServerboundClientTickEndPacket.INSTANCE);
		RecordingReader reader = recording.reader();
		try {
			this.header = reader.header();
			int delayMillis = config.s2cDelayMillis >= 0 ? config.s2cDelayMillis : header.pingMillis();
			this.feed = new RecordFeed(reader, tickEndId, C2SDecoder.playId(new ServerboundPlayerLoadedPacket()), delayMillis * 1000L);
			this.connection = new ReplayConnection(config.serverResourcePacks);
			this.motion = new MotionReplayer(config.preprocess.snapTeleportsEnabled(), config.preprocess.teleportSnapDistance);
			ActionReplayer actions = new ActionReplayer(minecraft, config.preprocess);
			ReplayPreprocessor preprocessor = new ReplayPreprocessor(config.preprocess, preprocessPlan);
			this.bootstrap = new ReplayBootstrap(minecraft, job, header, connection);
			this.ticks = new TickPipeline(minecraft, config, feed, connection, motion, actions, preprocessor, labels, stats);
			this.pacer = new FramePacer(minecraft, job, clock, stats);
		} catch (Throwable t) {
			try {
				reader.close();
			} catch (IOException suppressed) {
				t.addSuppressed(suppressed);
			}
			throw t;
		}
	}

	static void start(Job job, Minecraft minecraft, VirtualClock clock) throws IOException {
		startSession(new ReplaySession(job, minecraft, clock, new DiskReplayOutput()));
	}

	static void startStreaming(Job job, Minecraft minecraft, VirtualClock clock, StreamDaemon daemon) throws IOException {
		startSession(new ReplaySession(job, minecraft, clock, new StreamReplayOutput(daemon)));
	}

	private static void startSession(ReplaySession session) {
		current = session;
		try {
			session.bootstrap.connect();
		} catch (Throwable t) {
			current = null;
			session.closeFeedQuietly();
			throw t;
		}
	}

	boolean isStreaming() {
		return output.isStreaming();
	}

	static @Nullable ReplaySession current() {
		return current;
	}

	/** The {@code replay} entry of the frame being captured. */
	static @Nullable Map<String, Object> labelsForFrame() {
		ReplaySession session = current;
		return session == null ? null : session.labels.takeForFrame(session.pacer.replayMicros());
	}

	// ---- game loop hooks -------------------------------------------------------------------------

	void onLoopStart() {
		pacer.resetLoopFlags();
		if (output.isCancelRequested()) {
			if (stage == Stage.LOADING) {
				finishCancelledLoading();
				return;
			}
			if (stage == Stage.PLAYING) {
				beginDraining();
			}
		}
		switch (stage) {
			case LOADING -> {
				if (bootstrap.pumpLoading(feed)) {
					beginPlaying();
				}
			}
			case PLAYING -> pacer.stepPlaying(connection::takeSectionsTouched, this::deliverAt);
			case DRAINING -> stepDraining();
			case FINISHED -> {
			}
		}
		EncoderFrames.INSTANCE.setCapturing(pacer.capturingThisLoop());
	}

	void onClientTick() {
		LocalPlayer player = minecraft.player;
		if (stage != Stage.PLAYING || player == null) {
			return;
		}
		bootstrap.enforceProfileMainHand(player);
		ticks.onClientTick(player, pacer.replayMicros());
	}

	boolean replaceKeybinds() {
		return true;
	}

	boolean replaceSendChanges(LocalPlayer player) {
		if (stage == Stage.PLAYING) {
			motion.afterTick(player);
		}
		return true;
	}

	Vec3 steerMove(Entity entity, MoverType type, Vec3 delta) {
		LocalPlayer player = minecraft.player;
		if (stage != Stage.PLAYING || type != MoverType.SELF || player == null) {
			return delta;
		}
		if (entity == player) {
			return motion.steer(player, delta);
		}
		if (entity == MotionReplayer.drivenVehicle(player)) {
			return motion.steerVehicle(entity, delta);
		}
		return delta;
	}

	boolean skipRender() {
		return pacer.skipRenderThisLoop();
	}

	void beforeRender() {
		if (stage == Stage.PLAYING && minecraft.player != null) {
			bootstrap.enforceProfileMainHand(minecraft.player);
			motion.beforeFrame(minecraft.player, minecraft.getDeltaTracker().getGameTimeDeltaPartialTick(false));
		}
	}

	void afterRender() {
		if (pacer.capturingThisLoop()) {
			stats.onFrameCaptured();
			if (stats.framesCaptured() % PROGRESS_FRAMES == 0) {
				EncoderLog.LOGGER.info("{}: {} frames, recording at {} s", job.name(), stats.framesCaptured(), Math.round(pacer.replayMicros() / 1e6));
			}
		} else if (stage == Stage.PLAYING && !pacer.frameDue() && pacer.elapsedNanos() > 0) {
			labels.clearFrame();
			if (pacer.frameNumber() % PROGRESS_FRAMES == 0) {
				EncoderLog.LOGGER.info("{}: seeking at {} s", job.name(), Math.round(pacer.replayMicros() / 1e6));
			}
		}
		if (stage == Stage.PLAYING && pacer.elapsedNanos() > 0 && !pacer.frameDue() && pacer.replayFinished(feed.exhausted())) {
			beginDraining();
		}
	}

	// ---- stage transitions -----------------------------------------------------------------------

	private void beginPlaying() {
		long loaded = feed.loadedMicros();
		pacer.start(loaded);
		try {
			sink = output.openSink(job, header);
		} catch (IOException e) {
			throw new ReplayException("Could not open replay output", e);
		}
		EncoderFrames.INSTANCE.attach(sink);
		EncoderCapture.configureVision(config.streams);
		stage = Stage.PLAYING;
		stats.onPlayingStarted(loaded);
		EncoderLog.LOGGER.info("World loaded at {} s of the recording; capturing", loaded / 1e6);
	}

	private void deliverAt(long replayMicros) {
		try {
			feed.readAhead(replayMicros);
		} catch (IOException e) {
			throw new ReplayException("Could not read " + job.recording(), e);
		}
		feed.deliverS2C(replayMicros, bootstrap::receive);
	}

	private void beginDraining() {
		EncoderCapture.configureVision(List.of());
		stage = Stage.DRAINING;
		EncoderLog.LOGGER.info("Recording replayed up to {} s; finishing the episode", pacer.replayMicros() / 1e6);
	}

	private void stepDraining() {
		drainFrames++;
		if (EncoderCapture.allCapturedFramesPublished() || drainFrames > DRAIN_FRAMES) {
			finish();
		}
	}

	private void finish() {
		stage = Stage.FINISHED;
		EncoderFrames.INSTANCE.setCapturing(false);
		EncoderFrames.INSTANCE.attach(null);
		FrameSink active = sink;
		sink = null;
		output.finishPlaying(job, header, active, stats, ticks.preprocessStats(), connection.decodeErrors(),
			ticks.c2sDecodeErrors(), feed.gaps(), feed.warnings(), this::closeFeedQuietly, minecraft, clock, () -> current = null);
	}

	private void finishCancelledLoading() {
		stage = Stage.FINISHED;
		EncoderFrames.INSTANCE.setCapturing(false);
		EncoderFrames.INSTANCE.attach(null);
		output.finishCancelledLoading(job, stats, ticks.preprocessStats(), connection.decodeErrors(),
			ticks.c2sDecodeErrors(), feed.gaps(), feed.warnings(), this::closeFeedQuietly, minecraft, clock, () -> current = null);
	}

	void abortWithError(Throwable error) {
		stage = Stage.FINISHED;
		EncoderFrames.INSTANCE.setCapturing(false);
		EncoderFrames.INSTANCE.attach(null);
		try {
			EncoderCapture.configureVision(List.of());
		} catch (RuntimeException ignored) {
		}
		FrameSink active = sink;
		sink = null;
		output.abortWithError(job, error, active, this::closeFeedQuietly, minecraft, clock, () -> current = null);
	}

	private void closeFeedQuietly() {
		try {
			feed.close();
		} catch (IOException ignored) {
		}
	}
}
