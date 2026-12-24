package mod.kelvinlby.opencrafter.encoder.client;

import com.mojang.authlib.GameProfile;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import mod.kelvinlby.opencrafter.encoder.EncoderLog;
import mod.kelvinlby.opencrafter.encoder.format.McrecHeader;
import mod.kelvinlby.opencrafter.encoder.format.Phase;
import mod.kelvinlby.opencrafter.encoder.format.Rec;
import mod.kelvinlby.opencrafter.encoder.format.Recording;
import mod.kelvinlby.opencrafter.encoder.format.RecordingReader;
import mod.kelvinlby.opencrafter.encoder.mixin.DeltaTrackerTimerAccessor;
import mod.kelvinlby.opencrafter.encoder.mixin.MinecraftAccessor;
import mod.kelvinlby.opencrafter.encoder.output.EpisodeWriter;
import mod.kelvinlby.opencrafter.encoder.output.FrameSink;
import mod.kelvinlby.opencrafter.encoder.pipeline.EncodeConfig;
import mod.kelvinlby.opencrafter.encoder.pipeline.Job;
import mod.kelvinlby.opencrafter.encoder.preprocess.LiveActionRaycast;
import mod.kelvinlby.opencrafter.encoder.preprocess.PreprocessContext;
import mod.kelvinlby.opencrafter.encoder.preprocess.PreprocessPlan;
import mod.kelvinlby.opencrafter.encoder.preprocess.ReplayPreprocessor;
import mod.kelvinlby.opencrafter.encoder.preprocess.TickLookahead;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.DisconnectedScreen;
import net.minecraft.client.gui.screens.GenericMessageScreen;
import net.minecraft.client.gui.screens.LevelLoadingScreen;
import net.minecraft.client.gui.screens.ProgressScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.multiplayer.ClientHandshakePacketListenerImpl;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.multiplayer.LevelLoadTracker;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.ConnectionProtocol;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.PacketListener;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ServerboundClientTickEndPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerLoadedPacket;
import net.minecraft.network.protocol.login.ClientboundLoginFinishedPacket;
import net.minecraft.network.protocol.login.LoginProtocols;
import net.minecraft.util.Util;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.HumanoidArm;
import net.minecraft.world.entity.MoverType;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Replays one recording in this client and captures it. Driven from a few game-loop hooks:
 * <ol>
 *   <li><b>Loading</b>: the recording is fed as fast as the client takes it, up to the moment the
 *   recorded client finished loading the world; then the client is given time to load too.</li>
 *   <li><b>Playing</b>: the game clock is frozen and stepped one frame period per captured frame.
 *   S2C packets arrive when their recorded time is reached; the recorded client's ticks are
 *   re-enacted by {@link ActionReplayer} and {@link MotionReplayer}. When a frame's chunk meshes
 *   are still being built it is first rendered uncaptured (time stands still) until they are done.</li>
 *   <li><b>Draining</b>: capture stops, the last GPU readbacks land, the episode is closed.</li>
 * </ol>
 */
public final class ReplaySession {
	private static final long TICK_MICROS = 50_000;
	/** A recorded tick counts for the replay tick it ends closest to. */
	private static final long TICK_TOLERANCE_MICROS = TICK_MICROS / 2;
	/** Warm up normal rendering this far before capture begins so chunks and shaders settle cleanly. */
	private static final long SEEK_RENDER_LEAD_MICROS = 250_000;
	private static final long SEEK_RENDER_LEAD_FRAMES = 4;
	private static final int DRAIN_FRAMES = 240;
	private static final long PROGRESS_FRAMES = 1200;

	private static volatile @Nullable ReplaySession current;

	private final Job job;
	private final EncodeConfig config;
	private final Minecraft minecraft;
	private final VirtualClock clock;
	private final @Nullable StreamDaemon daemon;
	private final RecordFeed feed;
	private final McrecHeader header;
	private final ReplayConnection connection;
	private final MotionReplayer motion;
	private final ActionReplayer actions;
	private final ReplayPreprocessor preprocessor;
	private final ReplayLabels labels = new ReplayLabels();
	private final ChunkSettler settler = new ChunkSettler();
	private final ReplayStats stats = new ReplayStats();
	private final C2SDecoder decoder = new C2SDecoder();
	private long c2sDecodeErrors;
	private @Nullable FrameSink sink;
	private Stage stage = Stage.LOADING;
	private long replayMicros;
	private long elapsedNanos;
	private long frameNumber;
	private long skipFrames;
	private long captureFrames;
	private boolean capturingThisLoop;
	private boolean skipRenderThisLoop;
	private boolean frameDue;
	private int settleRenders;
	private int drainFrames;
	private @Nullable LocalPlayer lastPlayer;

	private enum Stage { LOADING, PLAYING, DRAINING, FINISHED }

	private ReplaySession(Job job, Minecraft minecraft, VirtualClock clock, @Nullable StreamDaemon daemon) throws IOException {
		this.job = job;
		this.config = job.config();
		this.minecraft = minecraft;
		this.clock = clock;
		this.daemon = daemon;
		Recording recording = Recording.open(job.recordingPath());
		PreprocessPlan preprocessPlan = PreprocessPlan.analyze(recording, config.preprocess);
		int tickEndId = C2SDecoder.playId(ServerboundClientTickEndPacket.INSTANCE);
		RecordingReader reader = recording.reader();
		this.header = reader.header();
		int delayMillis = config.s2cDelayMillis >= 0 ? config.s2cDelayMillis : header.pingMillis();
		this.feed = new RecordFeed(reader, tickEndId, C2SDecoder.playId(new ServerboundPlayerLoadedPacket()), delayMillis * 1000L);
		this.connection = new ReplayConnection(config.serverResourcePacks);
		this.motion = new MotionReplayer(config.preprocess.snapTeleportsEnabled());
		this.actions = new ActionReplayer(minecraft);
		this.preprocessor = new ReplayPreprocessor(config.preprocess, preprocessPlan);
	}

	static void start(Job job, Minecraft minecraft, VirtualClock clock) throws IOException {
		ReplaySession session = new ReplaySession(job, minecraft, clock, null);
		current = session;
		session.connect();
	}

	static void startStreaming(Job job, Minecraft minecraft, VirtualClock clock, StreamDaemon daemon) throws IOException {
		ReplaySession session = new ReplaySession(job, minecraft, clock, daemon);
		current = session;
		session.connect();
	}

	boolean isStreaming() {
		return daemon != null;
	}

	static @Nullable ReplaySession current() {
		return current;
	}

	/** The {@code replay} entry of the frame being captured. */
	static @Nullable Map<String, Object> labelsForFrame() {
		ReplaySession session = current;
		return session == null ? null : session.labels.takeForFrame(session.replayMicros);
	}

	// ---- game loop hooks -------------------------------------------------------------------------

	/** Start of each game loop iteration, before ticks and rendering. */
	void onLoopStart() {
		capturingThisLoop = false;
		skipRenderThisLoop = false;
		if (daemon != null && daemon.isCancelRequested()) {
			if (stage == Stage.LOADING) {
				finishCancelledLoading();
				return;
			}
			if (stage == Stage.PLAYING) {
				beginDraining();
			}
		}
		switch (stage) {
			case LOADING -> pumpLoading();
			case PLAYING -> stepPlaying();
			case DRAINING -> stepDraining();
			case FINISHED -> {
			}
		}
		EncoderFrames.INSTANCE.setCapturing(capturingThisLoop);
	}

	/** Start of a client tick. */
	void onClientTick() {
		LocalPlayer player = minecraft.player;
		if (stage != Stage.PLAYING || player == null) {
			return;
		}
		enforceProfileMainHand(player);
		if (player != lastPlayer) {
			motion.reset();
			actions.reset();
			preprocessor.reset();
			lastPlayer = player;
		}
		if (connection.takeTeleported()) {
			motion.onServerTeleport();
			preprocessor.onServerTeleport();
		}
		List<TickGroup> due = feed.takeTicksUntil(replayMicros + TICK_TOLERANCE_MICROS);
		List<TickGroup> futureGroups = feed.peekNextTicks(ReplayPreprocessor.LOOKAHEAD_TICKS);
		@SuppressWarnings("unchecked")
		List<Packet<?>>[] futureCache = new List[futureGroups.size()];
		PreprocessContext baseCtx = preprocessContext(player);
		List<Packet<?>> packets = new ArrayList<>();
		boolean snapMainHand = false;
		boolean anyActivity = false;
		boolean nextHasClick0 = false;
		if (due.isEmpty()) {
			PreprocessContext ctx = baseCtx.withLookahead(tickLookahead(List.of(), 0, futureGroups, futureCache));
			ReplayPreprocessor.Result preprocessed = preprocessor.processTick(List.of(), ctx);
			packets.addAll(preprocessed.packets());
			snapMainHand = preprocessed.snapMainHand();
			anyActivity = preprocessed.anyActivity();
			nextHasClick0 = preprocessed.nextHasClick0();
		} else {
			List<List<Packet<?>>> decodedDue = new ArrayList<>(due.size());
			for (TickGroup tick : due) {
				decodedDue.add(decodeGroup(tick, true));
			}
			for (int i = 0; i < decodedDue.size(); i++) {
				PreprocessContext ctx = baseCtx.withLookahead(tickLookahead(decodedDue, i + 1, futureGroups, futureCache));
				ReplayPreprocessor.Result preprocessed = preprocessor.processTick(decodedDue.get(i), ctx);
				packets.addAll(preprocessed.packets());
				snapMainHand |= preprocessed.snapMainHand();
				anyActivity |= preprocessed.anyActivity();
				nextHasClick0 = preprocessed.nextHasClick0();
			}
		}
		labels.onTick(due.size(), packets);
		stats.onRecordedTicks(due.size());
		List<Packet<?>> tickAction = new ArrayList<>();
		for (Packet<?> packet : packets) {
			if (RecordedPackets.isMotion(packet)) {
				motion.accept(packet);
			} else if (!RecordedPackets.isBookkeeping(packet)) {
				tickAction.add(packet);
			}
		}
		motion.beforeTick(player);
		if (minecraft.gameMode != null) {
			actions.replayTick(player, tickAction, snapMainHand, anyActivity, nextHasClick0,
				config.preprocess.outOfWorldDigsEnabled(), config.preprocess.autoCloseInventoryEnabled());
		}
	}

	private PreprocessContext preprocessContext(LocalPlayer player) {
		int minY = player.level().getMinY();
		int maxY = player.level().getMaxY() + 1;
		var keys = player.input.keyPresses;
		boolean movingKeys = keys.forward() || keys.backward() || keys.left() || keys.right();
		return new PreprocessContext(player.position(), player.getEyePosition(), minY, maxY,
			actions.isDigging(), player.isPassenger(), player.isShiftKeyDown(), movingKeys,
			new LiveActionRaycast(player, player.level()), TickLookahead.EMPTY);
	}

	private TickLookahead tickLookahead(List<List<Packet<?>>> decodedDue, int startDueIdx,
										List<TickGroup> futureGroups, @Nullable List<Packet<?>>[] futureCache) {
		int dueRemaining = Math.max(0, decodedDue.size() - startDueIdx);
		int total = dueRemaining + futureGroups.size();
		if (total == 0) {
			return TickLookahead.EMPTY;
		}
		return new TickLookahead() {
			@Override
			public int available() {
				return total;
			}

			@Override
			public List<Packet<?>> tick(int offset) {
				if (offset < 0 || offset >= total) {
					return List.of();
				}
				if (offset < dueRemaining) {
					return decodedDue.get(startDueIdx + offset);
				}
				int futureIdx = offset - dueRemaining;
				List<Packet<?>> cached = futureCache[futureIdx];
				if (cached == null) {
					cached = decodeGroup(futureGroups.get(futureIdx), false);
					futureCache[futureIdx] = cached;
				}
				return cached;
			}
		};
	}

	/**
	 * The game's own key handling never runs: input comes from the recording. (Actions are not
	 * re-enacted there, because the game skips key handling while a screen is open, and a recorded
	 * client acts in screens too.)
	 */
	boolean replaceKeybinds() {
		return true;
	}

	/** Replaces the player's own movement packets with the recorded ones. */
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

	/** True during far pre-roll seeking when world ticks must advance but 3D rendering can be skipped. */
	boolean skipRender() {
		return skipRenderThisLoop;
	}

	/** Right before a frame renders. */
	void beforeRender() {
		if (stage == Stage.PLAYING && minecraft.player != null) {
			enforceProfileMainHand(minecraft.player);
			motion.beforeFrame(minecraft.player, minecraft.getDeltaTracker().getGameTimeDeltaPartialTick(false));
		}
	}

	/** After a frame rendered. */
	void afterRender() {
		if (capturingThisLoop) {
			stats.onFrameCaptured();
			logProgressEvery(PROGRESS_FRAMES);
		} else if (stage == Stage.PLAYING && !frameDue && elapsedNanos > 0) {
			labels.clearFrame();
			if (frameNumber % PROGRESS_FRAMES == 0) {
				EncoderLog.LOGGER.info("{}: seeking at {} s", job.name(), Math.round(replayMicros / 1e6));
			}
		}
		// The loading iteration can consume the final record. Still render the first frame.
		if (stage == Stage.PLAYING && elapsedNanos > 0 && !frameDue && replayFinished()) {
			beginDraining();
		}
	}

	// ---- stages --------------------------------------------------------------------------------

	private void connect() {
		ServerData server = new ServerData(job.name(), "replay", ServerData.Type.OTHER);
		minecraft.gui.setScreen(new GenericMessageScreen(Component.literal("Replaying " + job.name())));
		connection.initiateServerboundPlayConnection("replay", 25565, LoginProtocols.SERVERBOUND, LoginProtocols.CLIENTBOUND,
			new ClientHandshakePacketListenerImpl(connection, minecraft, server, null, false, null, status -> {
			}, new LevelLoadTracker(), null), false);
		((MinecraftAccessor) minecraft).openCrafterEncoder$setPendingConnection(connection);
		EncoderLog.LOGGER.info("Replaying {} ({} by {}, {})", job.name(), header.minecraftVersion(), header.playerName(), job.recording());
	}

	/** Feeds the recording up to where its client had loaded the world, then waits for this client to load. */
	private void pumpLoading() {
		try {
			if (feed.loadedMicros() < 0) {
				feed.load(this::receive, connection::chunks);
			}
		} catch (IOException e) {
			throw new ReplayException("Could not read " + job.recording(), e);
		}
		if (clientLoaded()) {
			beginPlaying();
		}
	}

	private void beginPlaying() {
		long loaded = feed.loadedMicros();
		clock.freeze();
		alignTickPhase();
		replayMicros = loaded;
		skipFrames = (long) (config.startSeconds * config.fps);
		captureFrames = config.maxSeconds > 0 ? (long) Math.ceil(config.maxSeconds * config.fps) : Long.MAX_VALUE;
		if (daemon != null) {
			try {
				daemon.sendEpisodeStart(job, header);
			} catch (IOException e) {
				throw new ReplayException("Could not write episode start to stream", e);
			}
			sink = daemon.openSink(false);
		} else {
			sink = EncoderCapture.openEpisode(job);
		}
		EncoderFrames.INSTANCE.attach(sink);
		EncoderCapture.configureVision(config.streams);
		stage = Stage.PLAYING;
		stats.onPlayingStarted(loaded);
		EncoderLog.LOGGER.info("World loaded at {} s of the recording; capturing", loaded / 1e6);
	}

	/**
	 * One loop iteration while playing: either the next frame period (time advances, packets
	 * arrive, ticks run) or, while chunk meshes are still building, the same instant again.
	 */
	private void stepPlaying() {
		if (frameDue && (settler.allSectionsMeshed(minecraft) || settleRenders >= config.chunkSettleFrames)) {
			capturingThisLoop = selectedFrame();
			frameDue = false;
			settleRenders = 0;
			return;
		}
		if (frameDue) {
			settleRenders++;
			stats.onSettleRender();
			return;
		}
		advanceFrame();
		boolean selected = selectedFrame();
		if (!selected) {
			skipRenderThisLoop = isFarBeforeCapture();
			return;
		}
		boolean meshesPending = connection.takeSectionsTouched() || !settler.allSectionsMeshed(minecraft);
		if (config.chunkSettleFrames > 0 && meshesPending) {
			frameDue = true;
		} else {
			capturingThisLoop = true;
		}
	}

	private boolean isFarBeforeCapture() {
		if (skipFrames > 0 && frameNumber + SEEK_RENDER_LEAD_FRAMES <= skipFrames) {
			return true;
		}
		return job.clip() != null && replayMicros + SEEK_RENDER_LEAD_MICROS < job.clip().startMicros();
	}

	private boolean selectedFrame() {
		return frameNumber > skipFrames && (job.clip() == null || job.clip().contains(replayMicros));
	}

	private void advanceFrame() {
		// Round the absolute timestamp so fractional frame periods never accumulate drift.
		long nextNanos = Math.round(++frameNumber * 1e9 / config.fps);
		clock.advance(nextNanos - elapsedNanos);
		elapsedNanos = nextNanos;
		replayMicros = feed.loadedMicros() + Math.round(elapsedNanos / 1000.0);
		try {
			feed.readAhead(replayMicros);
		} catch (IOException e) {
			throw new ReplayException("Could not read " + job.recording(), e);
		}
		feed.deliverS2C(replayMicros, this::receive);
	}

	private boolean replayFinished() {
		return feed.exhausted() || stats.framesCaptured() >= captureFrames
			|| (job.clip() != null && replayMicros >= job.clip().endMicros());
	}

	private void beginDraining() {
		EncoderCapture.configureVision(List.of());
		stage = Stage.DRAINING;
		EncoderLog.LOGGER.info("Recording replayed up to {} s; finishing the episode", replayMicros / 1e6);
	}

	/** Renders (uncaptured, time frozen) until every readback in flight reached the writer. */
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
		if (daemon != null) {
			finishStreaming();
			return;
		}
		try {
			FrameSink active = sink;
			sink = null;
			if (active instanceof EpisodeWriter episode) {
				episode.close();
				if (episode.written() == 0) {
					throw new IOException("No frames in the requested capture interval");
				}
				if (episode.written() != stats.framesCaptured()) {
					throw new IOException("Wrote " + episode.written() + " of " + stats.framesCaptured() + " frames");
				}
				Map<String, Long> preprocessStats = preprocessor.stats(actions.inventoryAutoClosed(), motion.teleportsSnapped(), actions.abandonedDigsAborted());
				EpisodeSummary.write(job, header, stats, preprocessStats, connection.decodeErrors(), c2sDecodeErrors, feed.gaps(), feed.warnings(), episode);
				EncoderLog.LOGGER.info("Preprocess stats for {}: {}", job.name(), preprocessStats);
			}
			feed.close();
		} catch (IOException e) {
			throw new ReplayException("Could not finish the episode", e);
		}
		EncoderLog.LOGGER.info("Episode {} done: {} frames", job.name(), stats.framesCaptured());
		current = null;
		minecraft.stop();
	}

	private void finishStreaming() {
		StreamDaemon stream = daemon;
		if (stream == null) {
			return;
		}
		boolean cancelled = stream.isCancelRequested() || (sink != null && sink.cancelled());
		long written = 0;
		try {
			FrameSink active = sink;
			sink = null;
			stream.clearActiveSink();
			if (active != null) {
				active.close();
				written = active.written();
			}
			feed.close();
			if (!cancelled) {
				if (written == 0) {
					throw new IOException("No frames in the requested capture interval");
				}
				if (written != stats.framesCaptured()) {
					throw new IOException("Streamed " + written + " of " + stats.framesCaptured() + " frames");
				}
			}
			Map<String, Long> preprocessStats = preprocessor.stats(actions.inventoryAutoClosed(), motion.teleportsSnapped(), actions.abandonedDigsAborted());
			stream.sendEpisodeEnd(job, written, cancelled, stats, preprocessStats, connection.decodeErrors(), c2sDecodeErrors, feed.gaps(), feed.warnings());
			EncoderLog.LOGGER.info("Streamed {} done: {} frames (cancelled={})", job.name(), written, cancelled);
		} catch (IOException e) {
			stream.sendJobError(job.name(), e, false);
		} finally {
			leaveStreamingWorld(stream);
		}
	}

	private void finishCancelledLoading() {
		StreamDaemon stream = daemon;
		stage = Stage.FINISHED;
		EncoderFrames.INSTANCE.setCapturing(false);
		EncoderFrames.INSTANCE.attach(null);
		if (stream == null) {
			return;
		}
		try {
			feed.close();
			Map<String, Long> preprocessStats = preprocessor.stats(actions.inventoryAutoClosed(), motion.teleportsSnapped(), actions.abandonedDigsAborted());
			stream.sendEpisodeEnd(job, 0, true, stats, preprocessStats, connection.decodeErrors(), c2sDecodeErrors, feed.gaps(), feed.warnings());
		} catch (IOException e) {
			EncoderLog.LOGGER.warn("Error while cancelling loading for {}", job.name(), e);
		} finally {
			leaveStreamingWorld(stream);
		}
	}

	void abortWithError(Throwable error) {
		StreamDaemon stream = daemon;
		stage = Stage.FINISHED;
		EncoderFrames.INSTANCE.setCapturing(false);
		EncoderFrames.INSTANCE.attach(null);
		try {
			EncoderCapture.configureVision(List.of());
		} catch (RuntimeException ignored) {
		}
		FrameSink active = sink;
		sink = null;
		if (stream != null) {
			stream.clearActiveSink();
		}
		if (active != null) {
			try {
				active.close();
			} catch (IOException ignored) {
			}
		}
		try {
			feed.close();
		} catch (IOException ignored) {
		}
		EncoderLog.LOGGER.warn("Streamed replay {} failed: {}", job.name(), error.getMessage(), error);
		if (stream != null) {
			stream.sendJobError(job.name(), error, false);
			leaveStreamingWorld(stream);
		} else {
			current = null;
			minecraft.stop();
		}
	}

	private void leaveStreamingWorld(StreamDaemon stream) {
		stream.clearCancel();
		clock.unfreeze();
		current = null;
		if (stream.shouldShutdown()) {
			stream.close();
			minecraft.stop();
		} else {
			minecraft.disconnect(new TitleScreen(), false);
		}
	}

	// ---- helpers ---------------------------------------------------------------------------------

	private List<Packet<?>> decodeGroup(TickGroup tick, boolean countErrors) {
		ClientPacketListener listener = minecraft.getConnection();
		List<Packet<?>> packets = new ArrayList<>(tick.records().size());
		if (listener == null) {
			return packets;
		}
		for (Rec rec : tick.records()) {
			try {
				packets.add(decoder.decodePlay(rec.data(), listener.registryAccess()));
			} catch (RuntimeException e) {
				if (countErrors) {
					c2sDecodeErrors++;
					EncoderLog.warnThrottled("c2s-decode", "Skipped a recorded C2S packet that could not be decoded", e);
				}
			}
		}
		return packets;
	}

	private void logProgressEvery(long frames) {
		if (stats.framesCaptured() % frames == 0) {
			EncoderLog.LOGGER.info("{}: {} frames, recording at {} s", job.name(), stats.framesCaptured(), Math.round(replayMicros / 1e6));
		}
	}

	private void receive(Rec rec) {
		if (rec.phase() == Phase.HANDSHAKING || rec.phase() == Phase.STATUS) {
			return;
		}
		if (rec.phase() != Phase.LOGIN && listenerProtocol() == ConnectionProtocol.LOGIN) {
			connection.receive(syntheticLoginFinished());
		}
		connection.receive(rec.data());
		enforceProfileMainHand(minecraft.player);
	}

	private void enforceProfileMainHand(@Nullable LocalPlayer player) {
		if (!config.useProfileMainHand || player == null) {
			return;
		}
		HumanoidArm desired = minecraft.options.mainHand().get();
		if (player.getMainArm() != desired) {
			player.setMainArm(desired);
		}
	}

	private @Nullable ConnectionProtocol listenerProtocol() {
		PacketListener listener = connection.getPacketListener();
		return listener == null ? null : listener.protocol();
	}

	/** Recordings without a login phase (the 26.3 recorder starts at configuration) get the player's login made up. */
	private byte[] syntheticLoginFinished() {
		UUID uuid = header.playerUuid().isEmpty() ? UUID.nameUUIDFromBytes(header.playerName().getBytes()) : UUID.fromString(header.playerUuid());
		ClientboundLoginFinishedPacket packet = new ClientboundLoginFinishedPacket(new GameProfile(uuid, header.playerName()), uuid);
		ByteBuf buf = Unpooled.buffer();
		LoginProtocols.CLIENTBOUND.codec().encode(new FriendlyByteBuf(buf), packet);
		return ByteBufUtil.getBytes(buf);
	}

	private boolean clientLoaded() {
		ClientPacketListener listener = minecraft.getConnection();
		return minecraft.player != null && listener != null && listener.hasClientLoaded() && noLoadingScreen();
	}

	/**
	 * No connecting or level-loading screen covers the world any more. Any other screen counts as
	 * loaded: a player who joins dead sees the death screen, and a server may open a dialog right
	 * at join; both stay until the recorded client closes them, which is replayed while playing.
	 */
	private boolean noLoadingScreen() {
		Screen screen = minecraft.gui.screen();
		return !(screen instanceof GenericMessageScreen || screen instanceof LevelLoadingScreen || screen instanceof ProgressScreen
			|| screen instanceof ConnectScreen || screen instanceof DisconnectedScreen);
	}

	/** From now on every frame falls at the configured point within its tick (exactly, when fps is a multiple of 20). */
	private void alignTickPhase() {
		if (minecraft.getDeltaTracker() instanceof DeltaTracker.Timer timer) {
			DeltaTrackerTimerAccessor access = (DeltaTrackerTimerAccessor) timer;
			access.openCrafterEncoder$setLastMs(Util.getMillis());
			access.openCrafterEncoder$setDeltaTickResidual((float) Math.clamp(config.tickPhase, 0.0, 0.999));
		}
	}
}
