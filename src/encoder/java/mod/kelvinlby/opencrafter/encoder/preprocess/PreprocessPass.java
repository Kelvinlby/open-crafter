package mod.kelvinlby.opencrafter.encoder.preprocess;

import net.minecraft.network.protocol.Packet;

import java.util.List;
import java.util.Map;

/**
 * Single stage in the online replay preprocessing pipeline.
 * Each pass does one focused job and exposes its counters for {@code episode.json}.
 */
public interface PreprocessPass {
	/** Processes one recorded tick's C2S packets and returns the rewritten list. */
	List<Packet<?>> process(List<Packet<?>> packets, PreprocessContext ctx);

	/** Whether this pass wants the replayer to snap the first-person main-hand item on this tick. */
	default boolean wantsMainHandSnap() {
		return false;
	}

	/** Resets per-life/per-dimension state when the local player instance changes. */
	default void reset() {
	}

	/** Clears stale position/tracking state after a server teleport or setback. */
	default void onServerTeleport() {
	}

	/** Records this pass's counters into {@code out}. */
	void collectStats(Map<String, Long> out);
}
