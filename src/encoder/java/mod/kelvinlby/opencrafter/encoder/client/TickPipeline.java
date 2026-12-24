package mod.kelvinlby.opencrafter.encoder.client;

import mod.kelvinlby.opencrafter.encoder.EncoderLog;
import mod.kelvinlby.opencrafter.encoder.config.EncodeConfig;
import mod.kelvinlby.opencrafter.encoder.format.Rec;
import mod.kelvinlby.opencrafter.encoder.preprocess.LiveActionRaycast;
import mod.kelvinlby.opencrafter.encoder.preprocess.PreprocessContext;
import mod.kelvinlby.opencrafter.encoder.preprocess.ReplayPreprocessor;
import mod.kelvinlby.opencrafter.encoder.preprocess.TickLookahead;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.protocol.Packet;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Decodes due recorded C2S tick groups, runs online preprocessing with lazy lookahead, updates
 * replay labels/stats, and dispatches motion and actions for one client tick.
 */
final class TickPipeline {
	private static final long TICK_MICROS = 50_000;
	/** A recorded tick counts for the replay tick it ends closest to. */
	private static final long TICK_TOLERANCE_MICROS = TICK_MICROS / 2;

	private final Minecraft minecraft;
	private final EncodeConfig config;
	private final RecordFeed feed;
	private final ReplayConnection connection;
	private final MotionReplayer motion;
	private final ActionReplayer actions;
	private final ReplayPreprocessor preprocessor;
	private final ReplayLabels labels;
	private final ReplayStats stats;
	private final C2SDecoder decoder = new C2SDecoder();
	private long c2sDecodeErrors;
	private @Nullable LocalPlayer lastPlayer;

	TickPipeline(Minecraft minecraft, EncodeConfig config, RecordFeed feed, ReplayConnection connection,
				 MotionReplayer motion, ActionReplayer actions, ReplayPreprocessor preprocessor,
				 ReplayLabels labels, ReplayStats stats) {
		this.minecraft = minecraft;
		this.config = config;
		this.feed = feed;
		this.connection = connection;
		this.motion = motion;
		this.actions = actions;
		this.preprocessor = preprocessor;
		this.labels = labels;
		this.stats = stats;
	}

	void onClientTick(LocalPlayer player, long replayMicros) {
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
		int lookaheadCount = preprocessor.lookaheadTicks();
		List<TickGroup> futureGroups = lookaheadCount > 0 ? feed.peekNextTicks(lookaheadCount) : List.of();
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

	long c2sDecodeErrors() {
		return c2sDecodeErrors;
	}

	Map<String, Long> preprocessStats() {
		return preprocessor.stats(actions.inventoryAutoClosed(), motion.teleportsSnapped(), actions.abandonedDigsAborted());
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
}
