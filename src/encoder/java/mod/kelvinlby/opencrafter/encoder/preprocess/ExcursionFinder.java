package mod.kelvinlby.opencrafter.encoder.preprocess;

import mod.kelvinlby.opencrafter.encoder.preprocess.PacketInspect.TickMotion;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerboundSetCarriedItemPacket;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.util.List;

/**
 * Lookahead geometry and action-validity analyzer used by {@link RotationMerger} to find
 * stationary reversing rotation excursions.
 */
final class ExcursionFinder {
	private static final double REVERSAL_DOT_EPS = 1.0e-4;

	record ActionCheck(boolean valid, int worldActions, int endSlot) {
		static final ActionCheck INVALID = new ActionCheck(false, 0, -1);
	}

	private record FirstDistinctRot(int packetIndex, Rotation rotation) {
	}

	private ExcursionFinder() {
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

	static ActionCheck checkActions(List<Packet<?>> packets, int from, int to,
									Rotation candidate, Rotation original, int initialSlot, ActionRaycast raycast) {
		int worldActions = 0;
		int slot = initialSlot;
		for (int i = from; i < to; i++) {
			Packet<?> packet = packets.get(i);
			if (packet instanceof ServerboundSetCarriedItemPacket carried) {
				slot = carried.getSlot();
				continue;
			}
			if (PacketInspect.isBlockingDirectionalAction(packet)) {
				return ActionCheck.INVALID;
			}
			if (PacketInspect.isTargetedWorldAction(packet)) {
				if (!raycast.satisfies(candidate, original, packet, slot)) {
					return ActionCheck.INVALID;
				}
				worldActions++;
			}
		}
		return new ActionCheck(true, worldActions, slot);
	}

	/**
	 * Scans lookahead ticks starting from offset 0 to find the shortest stationary excursion that
	 * ends at a reversing {@code R_next} (before any movement) with all actions satisfied by {@code prevRot}.
	 *
	 * @return number of non-empty future ticks to also cancel ({@code >= 0}), or {@code -1} if {@code startRot} must be kept
	 */
	static int findReversalExcursion(Rotation prevRot, Rotation startRot, int startActions, int startSlot,
									 TickMotion startMotion, PreprocessContext ctx, int maxLookaheadTicks) {
		TickLookahead lookahead = ctx.lookahead();
		int limit = Math.min(maxLookaheadTicks, lookahead.available());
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
			TickMotion fMotion = PacketInspect.inspectMotion(future, simPos, simMovingKeys, simSneaking);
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
					if (PacketInspect.hasRotationBefore(future, distinct.packetIndex())) {
						ActionCheck pre = checkActions(future, 0, distinct.packetIndex(), prevRot, curRot, simSlot, ctx.raycast());
						if (!pre.valid()) {
							return -1;
						}
					}
					return nonEmptyFutureTicks;
				}
				// Extend across a further rotation step only if this tick also acts cleanly under prevRot
				// (e.g. multi-step bonemeal as a crop grows); actionless turns are R_next and stop here.
				Rotation futureEndRot = PacketInspect.lastRotation(future);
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

	private static @Nullable FirstDistinctRot findFirstDistinctRotation(List<Packet<?>> packets, Rotation reference) {
		for (int i = 0; i < packets.size(); i++) {
			Packet<?> packet = packets.get(i);
			if (packet instanceof ServerboundMovePlayerPacket move && move.hasRotation()) {
				Rotation rot = PacketInspect.rotationOf(move);
				if (!rot.approxEquals(reference, PacketInspect.ROT_EPS_DEG)) {
					return new FirstDistinctRot(i, rot);
				}
			}
		}
		return null;
	}
}
