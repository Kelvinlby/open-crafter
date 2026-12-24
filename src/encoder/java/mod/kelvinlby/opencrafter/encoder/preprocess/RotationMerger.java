package mod.kelvinlby.opencrafter.encoder.preprocess;

import mod.kelvinlby.opencrafter.encoder.preprocess.ExcursionFinder.ActionCheck;
import mod.kelvinlby.opencrafter.encoder.preprocess.PacketInspect.TickMotion;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Cancels stationary rotation flickers/detours when the previous rotation already satisfies strict
 * raycast and interaction reach for every action performed during the excursion.
 */
public final class RotationMerger implements PreprocessPass {
	public static final int MAX_LOOKAHEAD_TICKS = 20;

	private final int maxLookaheadTicks;
	private @Nullable Rotation effectiveRot;
	private @Nullable Vec3 lastPos;
	private boolean initialized;
	private boolean movingKeysHeld;
	private boolean sneakingHeld;
	private @Nullable PendingCancel pendingCancel;
	private long rotationsMerged;

	public RotationMerger() {
		this(MAX_LOOKAHEAD_TICKS);
	}

	public RotationMerger(int maxLookaheadTicks) {
		this.maxLookaheadTicks = Math.max(1, maxLookaheadTicks);
	}

	public int maxLookaheadTicks() {
		return maxLookaheadTicks;
	}

	@Override
	public void reset() {
		effectiveRot = null;
		lastPos = null;
		initialized = false;
		movingKeysHeld = false;
		sneakingHeld = false;
		pendingCancel = null;
	}

	@Override
	public void onServerTeleport() {
		effectiveRot = null;
		lastPos = null;
		pendingCancel = null;
	}

	@Override
	public void collectStats(Map<String, Long> out) {
		out.put("rotations_merged", rotationsMerged);
	}

	@Override
	public List<Packet<?>> process(List<Packet<?>> current, PreprocessContext ctx) {
		if (current.isEmpty()) {
			return current;
		}
		if (!initialized) {
			movingKeysHeld = ctx.movingKeys();
			sneakingHeld = ctx.sneaking();
			initialized = true;
		}
		Vec3 startPos = lastPos != null ? lastPos : (PacketInspect.isFinite(ctx.playerPos()) ? ctx.playerPos() : null);
		TickMotion motion = PacketInspect.inspectMotion(current, startPos, movingKeysHeld, sneakingHeld);
		boolean liveSynced = !ctx.passenger()
			&& motion.endPos() != null
			&& PacketInspect.isFinite(ctx.playerPos())
			&& motion.endPos().distanceToSqr(ctx.playerPos()) <= PacketInspect.MOVE_EPS_SQ;

		if (pendingCancel != null) {
			List<Packet<?>> continued = continuePendingCancel(current, motion, liveSynced, ctx);
			if (continued != null) {
				commitMotionState(motion, pendingCancelTarget(continued));
				return continued;
			}
			pendingCancel = null;
		}

		List<Packet<?>> work = mergeSameTickDetours(current, motion, liveSynced, ctx);
		Rotation tickRot = PacketInspect.lastRotation(work);
		if (tickRot != null && !tickRot.isFinite()) {
			commitMotionState(motion, effectiveRot);
			return work;
		}
		if (effectiveRot == null || tickRot == null || tickRot.approxEquals(effectiveRot, PacketInspect.ROT_EPS_DEG)) {
			commitMotionState(motion, tickRot != null ? tickRot : effectiveRot);
			return work;
		}
		if (!motion.stationary() || !liveSynced) {
			commitMotionState(motion, tickRot);
			return work;
		}

		ActionCheck currentActions = ExcursionFinder.checkActions(work, 0, work.size(), effectiveRot, tickRot, -1, ctx.raycast());
		if (!currentActions.valid()) {
			commitMotionState(motion, tickRot);
			return work;
		}

		int futureCancelTicks = ExcursionFinder.findReversalExcursion(
			effectiveRot, tickRot, currentActions.worldActions(), currentActions.endSlot(), motion, ctx, maxLookaheadTicks);
		if (futureCancelTicks >= 0) {
			List<Packet<?>> rewritten = PacketInspect.replaceRotations(work, effectiveRot);
			rotationsMerged++;
			if (futureCancelTicks > 0) {
				pendingCancel = new PendingCancel(effectiveRot, futureCancelTicks);
			}
			commitMotionState(motion, effectiveRot);
			return rewritten;
		}

		commitMotionState(motion, tickRot);
		return work;
	}

	private @Nullable List<Packet<?>> continuePendingCancel(List<Packet<?>> current, TickMotion motion,
															boolean liveSynced, PreprocessContext ctx) {
		PendingCancel active = pendingCancel;
		if (active == null || !motion.stationary() || !liveSynced) {
			return null;
		}
		Rotation originalRot = PacketInspect.lastRotation(current);
		if (originalRot != null && !originalRot.isFinite()) {
			return null;
		}
		Rotation checkOriginal = originalRot != null ? originalRot : active.target;
		ActionCheck check = ExcursionFinder.checkActions(current, 0, current.size(), active.target, checkOriginal, -1, ctx.raycast());
		if (!check.valid()) {
			return null;
		}
		List<Packet<?>> rewritten = PacketInspect.replaceRotations(current, active.target);
		active.remainingTicks--;
		if (active.remainingTicks <= 0) {
			pendingCancel = null;
		}
		return rewritten;
	}

	private Rotation pendingCancelTarget(List<Packet<?>> rewritten) {
		Rotation rot = PacketInspect.lastRotation(rewritten);
		return rot != null ? rot : effectiveRot;
	}

	/** Cancels interior rotation spikes within a single tick, e.g. {@code [Rot(flick), UseItemOn, Rot(back)]}. */
	private List<Packet<?>> mergeSameTickDetours(List<Packet<?>> current, TickMotion motion,
												 boolean liveSynced, PreprocessContext ctx) {
		if (!motion.stationary() || !liveSynced) {
			return current;
		}
		List<Integer> rotIndices = PacketInspect.rotationPacketIndices(current);
		if (rotIndices.size() < 2) {
			return current;
		}
		List<Packet<?>> out = null;
		Rotation before = effectiveRot;
		int slot = -1;
		int scanFrom = 0;
		for (int k = 0; k < rotIndices.size() - 1; k++) {
			int idx = rotIndices.get(k);
			int nextIdx = rotIndices.get(k + 1);
			slot = PacketInspect.lastSlotIn(current, scanFrom, idx, slot);
			scanFrom = nextIdx;
			Rotation here = PacketInspect.rotationOf(current.get(idx));
			Rotation next = PacketInspect.rotationOf(current.get(nextIdx));
			if (before != null && here.isFinite() && next.isFinite()
				&& !here.approxEquals(before, PacketInspect.ROT_EPS_DEG)
				&& !next.approxEquals(here, PacketInspect.ROT_EPS_DEG)
				&& ExcursionFinder.isReversal(before, here, next)) {
				ActionCheck seg = ExcursionFinder.checkActions(current, idx + 1, nextIdx, before, here, slot, ctx.raycast());
				slot = seg.endSlot();
				if (seg.valid() && seg.worldActions() >= 1) {
					if (out == null) {
						out = new ArrayList<>(current);
					}
					out.set(idx, PacketInspect.withRotation((ServerboundMovePlayerPacket) out.get(idx), before));
					rotationsMerged++;
					continue;
				}
			} else {
				slot = PacketInspect.lastSlotIn(current, idx + 1, nextIdx, slot);
			}
			if (here.isFinite()) {
				before = here;
			}
		}
		return out == null ? current : out;
	}

	private void commitMotionState(TickMotion motion, @Nullable Rotation newEffectiveRot) {
		effectiveRot = newEffectiveRot;
		lastPos = motion.endPos();
		movingKeysHeld = motion.endMovingKeys();
		sneakingHeld = motion.endSneaking();
	}

	static boolean isReversal(Rotation prev, Rotation peak, Rotation next) {
		return ExcursionFinder.isReversal(prev, peak, next);
	}

	private static final class PendingCancel {
		final Rotation target;
		int remainingTicks;

		PendingCancel(Rotation target, int remainingTicks) {
			this.target = target;
			this.remainingTicks = remainingTicks;
		}
	}
}
