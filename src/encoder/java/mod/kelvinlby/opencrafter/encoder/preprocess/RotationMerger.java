package mod.kelvinlby.opencrafter.encoder.preprocess;

import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ServerboundAttackPacket;
import net.minecraft.network.protocol.game.ServerboundInteractPacket;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerboundMoveVehiclePacket;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerCommandPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerInputPacket;
import net.minecraft.network.protocol.game.ServerboundSetCarriedItemPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemOnPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemPacket;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Cancels stationary rotation flickers/detours when the previous rotation already satisfies strict
 * raycast and interaction reach for every action performed during the excursion.
 *
 * <p>Guards against destroying smooth camera motion or movement-coupled orientation:
 * <ul>
 *   <li>Requires zero position change, zero vehicle movement, zero directional WASD input, and zero
 *   sneak/pose change throughout the excursion.</li>
 *   <li>Enforces any rotation immediately preceding a movement tick (movement is relative to yaw).</li>
 *   <li>Requires at least one targeted world action during the excursion (preserves look-arounds).</li>
 *   <li>Blocks cancellation on directional/non-targeted actions ({@code UseItem}, drops, bow release, stab).</li>
 *   <li>Requires a strict geometric reversal ({@code v_in . v_out < 0}) from {@code R_prev -> R_peak -> R_next},
 *   so monotonic pans and gentle curves are never made snappy.</li>
 * </ul>
 */
public final class RotationMerger implements PreprocessPass {
	public static final int MAX_LOOKAHEAD_TICKS = 20;

	private static final double MOVE_EPS_SQ = 1.0e-10;
	private static final double ROT_EPS_DEG = 1.0e-4;
	private static final double REVERSAL_DOT_EPS = 1.0e-4;

	private @Nullable Rotation effectiveRot;
	private @Nullable Vec3 lastPos;
	private boolean initialized;
	private boolean movingKeysHeld;
	private boolean sneakingHeld;
	private @Nullable PendingCancel pendingCancel;
	private long rotationsMerged;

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
		Vec3 startPos = lastPos != null ? lastPos : (isFinite(ctx.playerPos()) ? ctx.playerPos() : null);
		TickMotion motion = inspectMotion(current, startPos, movingKeysHeld, sneakingHeld);
		boolean liveSynced = !ctx.passenger()
			&& motion.endPos() != null
			&& isFinite(ctx.playerPos())
			&& motion.endPos().distanceToSqr(ctx.playerPos()) <= MOVE_EPS_SQ;

		if (pendingCancel != null) {
			List<Packet<?>> continued = continuePendingCancel(current, motion, liveSynced, ctx);
			if (continued != null) {
				commitMotionState(motion, pendingCancelTarget(continued));
				return continued;
			}
			pendingCancel = null;
		}

		List<Packet<?>> work = mergeSameTickDetours(current, motion, liveSynced, ctx);
		Rotation tickRot = lastRotation(work);
		if (tickRot != null && !tickRot.isFinite()) {
			commitMotionState(motion, effectiveRot);
			return work;
		}
		if (effectiveRot == null || tickRot == null || tickRot.approxEquals(effectiveRot, ROT_EPS_DEG)) {
			commitMotionState(motion, tickRot != null ? tickRot : effectiveRot);
			return work;
		}
		if (!motion.stationary() || !liveSynced) {
			commitMotionState(motion, tickRot);
			return work;
		}

		ActionCheck currentActions = checkActions(work, 0, work.size(), effectiveRot, tickRot, -1, ctx.raycast());
		if (!currentActions.valid()) {
			commitMotionState(motion, tickRot);
			return work;
		}

		int futureCancelTicks = findReversalExcursion(effectiveRot, tickRot, currentActions.worldActions(), currentActions.endSlot(), motion, ctx);
		if (futureCancelTicks >= 0) {
			List<Packet<?>> rewritten = replaceRotations(work, effectiveRot);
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
		Rotation originalRot = lastRotation(current);
		if (originalRot != null && !originalRot.isFinite()) {
			return null;
		}
		Rotation checkOriginal = originalRot != null ? originalRot : active.target;
		ActionCheck check = checkActions(current, 0, current.size(), active.target, checkOriginal, -1, ctx.raycast());
		if (!check.valid()) {
			return null;
		}
		List<Packet<?>> rewritten = replaceRotations(current, active.target);
		active.remainingTicks--;
		if (active.remainingTicks <= 0) {
			pendingCancel = null;
		}
		return rewritten;
	}

	private Rotation pendingCancelTarget(List<Packet<?>> rewritten) {
		Rotation rot = lastRotation(rewritten);
		return rot != null ? rot : effectiveRot;
	}

	/**
	 * Cancels interior rotation spikes within a single tick, e.g. {@code [Rot(flick), UseItemOn, Rot(back)]},
	 * before checking cross-tick excursions.
	 */
	private List<Packet<?>> mergeSameTickDetours(List<Packet<?>> current, TickMotion motion,
												 boolean liveSynced, PreprocessContext ctx) {
		if (!motion.stationary() || !liveSynced) {
			return current;
		}
		List<Integer> rotIndices = rotationPacketIndices(current);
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
			slot = lastSlotIn(current, scanFrom, idx, slot);
			scanFrom = nextIdx;
			Rotation here = rotationOf(current.get(idx));
			Rotation next = rotationOf(current.get(nextIdx));
			if (before != null && here.isFinite() && next.isFinite()
				&& !here.approxEquals(before, ROT_EPS_DEG) && !next.approxEquals(here, ROT_EPS_DEG)
				&& isReversal(before, here, next)) {
				ActionCheck seg = checkActions(current, idx + 1, nextIdx, before, here, slot, ctx.raycast());
				slot = seg.endSlot();
				if (seg.valid() && seg.worldActions() >= 1) {
					if (out == null) {
						out = new ArrayList<>(current);
					}
					out.set(idx, withRotation((ServerboundMovePlayerPacket) out.get(idx), before));
					rotationsMerged++;
					continue;
				}
			} else {
				slot = lastSlotIn(current, idx + 1, nextIdx, slot);
			}
			if (here.isFinite()) {
				before = here;
			}
		}
		return out == null ? current : out;
	}

	/**
	 * Scans lookahead ticks starting from offset 0 to find the shortest stationary excursion that
	 * ends at a reversing {@code R_next} (before any movement) with all actions satisfied by {@code prevRot}.
	 *
	 * @return number of non-empty future ticks to also cancel ({@code >= 0}), or {@code -1} if {@code startRot} must be kept
	 */
	private int findReversalExcursion(Rotation prevRot, Rotation startRot, int startActions, int startSlot,
									  TickMotion startMotion, PreprocessContext ctx) {
		TickLookahead lookahead = ctx.lookahead();
		int limit = Math.min(MAX_LOOKAHEAD_TICKS, lookahead.available());
		Vec3 simPos = startMotion.endPos();
		boolean simMovingKeys = startMotion.endMovingKeys();
		boolean simSneaking = startMotion.endSneaking();
		Rotation curRot = startRot;
		Rotation peakRot = startRot;
		double peakDist = prevRot.angularDistance(startRot);
		int totalActions = startActions;
		int simSlot = startSlot;
		int nonEmptyFutureTicks = 0;

		for (int offset = 0; offset < limit; offset++) {
			List<Packet<?>> future = lookahead.tick(offset);
			if (future.isEmpty()) {
				continue;
			}
			TickMotion fMotion = inspectMotion(future, simPos, simMovingKeys, simSneaking);
			// Rotation before a movement (or pose/vehicle change) is always enforced.
			if (!fMotion.stationary()) {
				return -1;
			}
			FirstDistinctRot distinct = findFirstDistinctRotation(future, curRot);
			if (distinct != null) {
				if (!distinct.rotation().isFinite()) {
					return -1;
				}
				if (totalActions >= 1 && isReversal(prevRot, peakRot, distinct.rotation())) {
					// In vanilla ticks, actions precede MovePlayerPacket and execute under this tick's R_next.
					// Only validate actions before distinct.packetIndex() if an earlier rotation packet in this
					// tick explicitly kept curRot active prior to the rotation change.
					if (hasRotationBefore(future, distinct.packetIndex())) {
						ActionCheck pre = checkActions(future, 0, distinct.packetIndex(), prevRot, curRot, simSlot, ctx.raycast());
						if (!pre.valid()) {
							return -1;
						}
					}
					return nonEmptyFutureTicks;
				}
				// Extend across a further rotation step only if this tick also acts cleanly under prevRot
				// (e.g. multi-step bonemeal as a crop grows); actionless turns are R_next and stop here.
				Rotation futureEndRot = lastRotation(future);
				Rotation checkOrig = futureEndRot != null && futureEndRot.isFinite() ? futureEndRot : distinct.rotation();
				ActionCheck fActions = checkActions(future, 0, future.size(), prevRot, checkOrig, simSlot, ctx.raycast());
				if (!fActions.valid() || fActions.worldActions() == 0) {
					return -1;
				}
				totalActions += fActions.worldActions();
				simSlot = fActions.endSlot();
				curRot = checkOrig;
				double dist = prevRot.angularDistance(curRot);
				if (dist > peakDist) {
					peakDist = dist;
					peakRot = curRot;
				}
			} else {
				ActionCheck fActions = checkActions(future, 0, future.size(), prevRot, curRot, simSlot, ctx.raycast());
				if (!fActions.valid()) {
					return -1;
				}
				totalActions += fActions.worldActions();
				simSlot = fActions.endSlot();
			}
			nonEmptyFutureTicks++;
			simPos = fMotion.endPos();
			simMovingKeys = fMotion.endMovingKeys();
			simSneaking = fMotion.endSneaking();
		}
		return -1;
	}

	private void commitMotionState(TickMotion motion, @Nullable Rotation newEffectiveRot) {
		effectiveRot = newEffectiveRot;
		lastPos = motion.endPos();
		movingKeysHeld = motion.endMovingKeys();
		sneakingHeld = motion.endSneaking();
	}

	/**
	 * True when {@code prev -> peak -> next} reverses direction ({@code v_in . v_out < 0}, i.e. bend
	 * angle strictly greater than 90 degrees). Monotonic pans and gentle curves always have dot >= 0.
	 */
	static boolean isReversal(Rotation prev, Rotation peak, Rotation next) {
		if (!prev.isFinite() || !peak.isFinite() || !next.isFinite()) {
			return false;
		}
		double inYaw = prev.deltaYawTo(peak);
		double inPitch = prev.deltaPitchTo(peak);
		double outYaw = peak.deltaYawTo(next);
		double outPitch = peak.deltaPitchTo(next);
		return inYaw * outYaw + inPitch * outPitch < -REVERSAL_DOT_EPS;
	}

	private static boolean hasRotationBefore(List<Packet<?>> packets, int beforeIdx) {
		for (int i = 0; i < beforeIdx; i++) {
			if (packets.get(i) instanceof ServerboundMovePlayerPacket move && move.hasRotation()) {
				return true;
			}
		}
		return false;
	}

	private static boolean isFinite(@Nullable Vec3 v) {
		return v != null && Double.isFinite(v.x) && Double.isFinite(v.y) && Double.isFinite(v.z);
	}

	private static TickMotion inspectMotion(List<Packet<?>> packets, @Nullable Vec3 startPos,
											boolean startMovingKeys, boolean startSneaking) {
		Vec3 pos = startPos;
		boolean moved = false;
		boolean movingKeys = startMovingKeys;
		boolean anyMovingKeys = startMovingKeys;
		boolean sneaking = startSneaking;
		boolean poseChanged = false;

		for (Packet<?> packet : packets) {
			if (packet instanceof ServerboundMovePlayerPacket move && move.hasPosition()) {
				Vec3 nextPos = new Vec3(move.getX(0), move.getY(0), move.getZ(0));
				if (!isFinite(nextPos)) {
					moved = true;
					continue;
				}
				if (pos != null && nextPos.distanceToSqr(pos) > MOVE_EPS_SQ) {
					moved = true;
				}
				pos = nextPos;
			} else if (packet instanceof ServerboundMoveVehiclePacket) {
				moved = true;
			} else if (packet instanceof ServerboundPlayerInputPacket in) {
				var input = in.input();
				movingKeys = input.forward() || input.backward() || input.left() || input.right();
				if (movingKeys) {
					anyMovingKeys = true;
				}
				if (input.shift() != sneaking) {
					poseChanged = true;
					sneaking = input.shift();
				}
			} else if (packet instanceof ServerboundPlayerCommandPacket cmd
				&& cmd.getAction() == ServerboundPlayerCommandPacket.Action.START_FALL_FLYING) {
				poseChanged = true;
			}
		}
		return new TickMotion(!moved && !anyMovingKeys && !poseChanged, pos, movingKeys, sneaking);
	}

	private static ActionCheck checkActions(List<Packet<?>> packets, int from, int to,
											Rotation candidate, Rotation original, int initialSlot, ActionRaycast raycast) {
		int worldActions = 0;
		int slot = initialSlot;
		for (int i = from; i < to; i++) {
			Packet<?> packet = packets.get(i);
			if (packet instanceof ServerboundSetCarriedItemPacket carried) {
				slot = carried.getSlot();
				continue;
			}
			if (isBlockingDirectionalAction(packet)) {
				return ActionCheck.INVALID;
			}
			if (isTargetedWorldAction(packet)) {
				if (!raycast.satisfies(candidate, original, packet, slot)) {
					return ActionCheck.INVALID;
				}
				worldActions++;
			}
		}
		return new ActionCheck(true, worldActions, slot);
	}

	private static int lastSlotIn(List<Packet<?>> packets, int from, int to, int initialSlot) {
		int slot = initialSlot;
		for (int i = from; i < to; i++) {
			if (packets.get(i) instanceof ServerboundSetCarriedItemPacket carried) {
				slot = carried.getSlot();
			}
		}
		return slot;
	}

	private static boolean isTargetedWorldAction(Packet<?> packet) {
		if (packet instanceof ServerboundUseItemOnPacket
			|| packet instanceof ServerboundAttackPacket
			|| packet instanceof ServerboundInteractPacket) {
			return true;
		}
		if (packet instanceof ServerboundPlayerActionPacket action) {
			return switch (action.getAction()) {
				case START_DESTROY_BLOCK, CHANGE_DESTROY_DIRECTION, STOP_DESTROY_BLOCK -> true;
				default -> false;
			};
		}
		return false;
	}

	private static boolean isBlockingDirectionalAction(Packet<?> packet) {
		if (packet instanceof ServerboundUseItemPacket) {
			return true;
		}
		if (packet instanceof ServerboundPlayerActionPacket action) {
			return switch (action.getAction()) {
				case DROP_ITEM, DROP_ALL_ITEMS, RELEASE_USE_ITEM, STAB -> true;
				default -> false;
			};
		}
		return false;
	}

	private static @Nullable FirstDistinctRot findFirstDistinctRotation(List<Packet<?>> packets, Rotation reference) {
		for (int i = 0; i < packets.size(); i++) {
			Packet<?> packet = packets.get(i);
			if (packet instanceof ServerboundMovePlayerPacket move && move.hasRotation()) {
				Rotation rot = rotationOf(move);
				if (!rot.approxEquals(reference, ROT_EPS_DEG)) {
					return new FirstDistinctRot(i, rot);
				}
			}
		}
		return null;
	}

	private static List<Integer> rotationPacketIndices(List<Packet<?>> packets) {
		List<Integer> indices = new ArrayList<>(2);
		for (int i = 0; i < packets.size(); i++) {
			if (packets.get(i) instanceof ServerboundMovePlayerPacket move && move.hasRotation()) {
				indices.add(i);
			}
		}
		return indices;
	}

	private static @Nullable Rotation lastRotation(List<Packet<?>> packets) {
		for (int i = packets.size() - 1; i >= 0; i--) {
			if (packets.get(i) instanceof ServerboundMovePlayerPacket move && move.hasRotation()) {
				return rotationOf(move);
			}
		}
		return null;
	}

	private static Rotation rotationOf(Packet<?> packet) {
		ServerboundMovePlayerPacket move = (ServerboundMovePlayerPacket) packet;
		return new Rotation(move.getYRot(0), move.getXRot(0));
	}

	private static List<Packet<?>> replaceRotations(List<Packet<?>> packets, Rotation target) {
		List<Packet<?>> out = null;
		for (int i = 0; i < packets.size(); i++) {
			Packet<?> packet = packets.get(i);
			if (packet instanceof ServerboundMovePlayerPacket move && move.hasRotation()) {
				if (out == null) {
					out = new ArrayList<>(packets);
				}
				out.set(i, withRotation(move, target));
			}
		}
		return out == null ? packets : out;
	}

	private static ServerboundMovePlayerPacket withRotation(ServerboundMovePlayerPacket move, Rotation target) {
		if (move.hasPosition()) {
			return new ServerboundMovePlayerPacket.PosRot(move.getX(0), move.getY(0), move.getZ(0),
				target.yaw(), target.pitch(), move.isOnGround(), move.horizontalCollision());
		}
		return new ServerboundMovePlayerPacket.Rot(target.yaw(), target.pitch(), move.isOnGround(), move.horizontalCollision());
	}

	private record TickMotion(boolean stationary, @Nullable Vec3 endPos, boolean endMovingKeys, boolean endSneaking) {
	}

	private record ActionCheck(boolean valid, int worldActions, int endSlot) {
		static final ActionCheck INVALID = new ActionCheck(false, 0, -1);
	}

	private record FirstDistinctRot(int packetIndex, Rotation rotation) {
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
