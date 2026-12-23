package mod.kelvinlby.opencrafter.encoder.preprocess;

import mod.kelvinlby.opencrafter.encoder.pipeline.EncodeConfig;
import net.minecraft.network.protocol.Packet;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Staged replay preprocessing pipeline. Composes every enabled {@link PreprocessPass} in a fixed,
 * well-defined order and tracks per-tick activity and statistics for {@code episode.json}.
 */
public final class ReplayPreprocessor {
	/** Maximum number of future ticks any built-in online pass needs to peek ahead. */
	public static final int LOOKAHEAD_TICKS = RotationMerger.MAX_LOOKAHEAD_TICKS;

	public record Result(List<Packet<?>> packets, boolean snapMainHand, boolean anyActivity, boolean nextHasClick0) {
	}

	private final List<PreprocessPass> passes;
	private final boolean trackActivity;
	private final ActivityTracker activity = new ActivityTracker();

	public ReplayPreprocessor(EncodeConfig.Preprocess config, PreprocessPlan plan) {
		this.passes = buildPasses(config, plan);
		this.trackActivity = config.autoCloseInventoryEnabled();
	}

	private static List<PreprocessPass> buildPasses(EncodeConfig.Preprocess config, PreprocessPlan plan) {
		if (!config.enabled) {
			return List.of();
		}
		List<PreprocessPass> list = new ArrayList<>();
		if (config.outOfWorldDigsEnabled()) {
			list.add(new OutOfWorldDigFilter());
		}
		if (config.slotPruningEnabled()) {
			list.add(new SlotPruner.Pass(plan.slotPlan()));
		}
		if (config.offhandAirplaceEnabled()) {
			list.add(new OffhandAirplaceRewriter());
		}
		if (config.rotationMergingEnabled()) {
			list.add(new RotationMerger());
		}
		if (config.silentSwapExpansionEnabled()) {
			list.add(new SilentSwapExpander());
		}
		return List.copyOf(list);
	}

	public Result processTick(List<Packet<?>> current, PreprocessContext ctx) {
		List<Packet<?>> next = ctx.lookahead().available() > 0 ? ctx.lookahead().tick(0) : List.of();
		boolean nextHasClick0 = ActivityTracker.hasInventoryClick(next);
		if (passes.isEmpty() && !trackActivity) {
			return new Result(current, false, false, nextHasClick0);
		}
		List<Packet<?>> packets = current;
		boolean snapMainHand = false;
		for (PreprocessPass pass : passes) {
			packets = pass.process(packets, ctx);
			snapMainHand |= pass.wantsMainHandSnap();
		}
		boolean anyActivity = trackActivity && activity.detectActivity(packets);
		return new Result(packets, snapMainHand, anyActivity, nextHasClick0);
	}

	public void reset() {
		for (PreprocessPass pass : passes) {
			pass.reset();
		}
		activity.reset();
	}

	public void onServerTeleport() {
		for (PreprocessPass pass : passes) {
			pass.onServerTeleport();
		}
		activity.onServerTeleport();
	}

	public Map<String, Long> stats(long inventoryAutoClosed, long teleportsSnapped, long abandonedDigsAborted) {
		Map<String, Long> map = new LinkedHashMap<>();
		for (PreprocessPass pass : passes) {
			pass.collectStats(map);
		}
		map.put("inventory_auto_closed", inventoryAutoClosed);
		map.put("teleports_snapped", teleportsSnapped);
		map.put("abandoned_digs_aborted", abandonedDigsAborted);
		return map;
	}
}
