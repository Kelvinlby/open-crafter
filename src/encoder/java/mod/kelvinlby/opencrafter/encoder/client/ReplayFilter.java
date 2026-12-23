package mod.kelvinlby.opencrafter.encoder.client;

import net.minecraft.core.BlockPos;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ServerboundAttackPacket;
import net.minecraft.network.protocol.game.ServerboundContainerClickPacket;
import net.minecraft.network.protocol.game.ServerboundInteractPacket;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerboundMoveVehiclePacket;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.network.protocol.game.ServerboundPunchPacket;
import net.minecraft.network.protocol.game.ServerboundSetCarriedItemPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemOnPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemPacket;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Encoder-only replay sanitizer for non-vanilla anarchy client quirks:
 * <ul>
 *   <li>Suppresses 1-tick rotate-and-rotate-back flicks (behaves as if nothing rotated).</li>
 *   <li>Rewrites Grim offhand-swap airplace ({@code SWAP_ITEM_WITH_OFFHAND} + {@code UseItemOn(OFF_HAND)}
 *   + {@code SWAP_ITEM_WITH_OFFHAND}) to place directly from {@code MAIN_HAND} without swapping.</li>
 *   <li>Expands same-tick silent hotbar swaps ({@code SetCarriedItem(B) -> act -> SetCarriedItem(A)})
 *   by deferring the swap-back to the next tick and signalling a hand-item snap so the swap and
 *   placed item are visibly held.</li>
 *   <li>Drops out-of-world / impossible-reach dummy digging packets (e.g. {@code y = -999}).</li>
 *   <li>Reports per-tick player movement/rotation/in-world activity for auto-closing stuck inventory screens.</li>
 * </ul>
 */
final class ReplayFilter {
	private static final double FLICK_MIN_DEG = 30.0;
	private static final double FLICK_RETURN_MAX_DEG = 15.0;
	private static final double MAX_DIG_REACH_SQ = 100.0; // 10 blocks
	private static final double MOVE_EPS_SQ = 1.0e-10;    // 1e-5 blocks
	private static final double ROT_EPS_DEG = 1.0e-4;

	record Context(Vec3 eyePos, int minY, int maxY, boolean digging) {
	}

	record Result(List<Packet<?>> packets, boolean snapMainHand, boolean anyActivity, boolean nextHasClick0) {
	}

	private record Rotation(float yaw, float pitch) {
	}

	private final boolean enabled;
	private final SlotSelectionPlan slotPlan;
	private @Nullable Rotation prevRot;
	private @Nullable Vec3 prevPos;
	private @Nullable Vec3 prevVehiclePos;
	private @Nullable Rotation prevActivityRot;
	private boolean dropNextOffhandSwap;
	private @Nullable ServerboundSetCarriedItemPacket deferredSwapBack;
	private int slotSwitchOrdinal;

	private long flicksSuppressed;
	private long offhandAirplacesRewritten;
	private long idleSlotSwitchesDropped;
	private long silentSwapsExpanded;
	private long outOfWorldDigsDropped;

	ReplayFilter(boolean enabled) {
		this(enabled, SlotSelectionPlan.PASSTHROUGH);
	}

	ReplayFilter(boolean enabled, SlotSelectionPlan slotPlan) {
		this.enabled = enabled;
		this.slotPlan = slotPlan;
	}

	void reset() {
		prevRot = null;
		prevPos = null;
		prevVehiclePos = null;
		prevActivityRot = null;
		dropNextOffhandSwap = false;
		deferredSwapBack = null;
	}

	/** Clears previous position after a server teleport so the next tick does not treat stale deltas oddly. */
	void onServerTeleport() {
		prevPos = null;
	}

	Result filterTick(List<Packet<?>> current, List<Packet<?>> next, Context ctx) {
		if (!enabled) {
			return new Result(current, false, false, hasClick0(next));
		}
		List<Packet<?>> packets = filterOutOfWorldDigs(current, ctx);
		packets = pruneIdleSlotSwitches(packets);
		packets = suppressRotationFlicks(packets, next);
		packets = rewriteOffhandAirplace(packets, next);
		SwapOutcome swaps = expandSilentSwaps(packets, next);
		packets = swaps.packets();
		boolean activity = detectActivity(packets);
		return new Result(packets, swaps.snapMainHand(), activity, hasClick0(next));
	}

	Map<String, Long> stats(long inventoryAutoClosed, long teleportsSnapped, long abandonedDigsAborted) {
		Map<String, Long> map = new LinkedHashMap<>();
		map.put("flicks_suppressed", flicksSuppressed);
		map.put("offhand_airplaces_rewritten", offhandAirplacesRewritten);
		map.put("idle_slot_switches_dropped", idleSlotSwitchesDropped);
		map.put("silent_swaps_expanded", silentSwapsExpanded);
		map.put("out_of_world_digs_dropped", outOfWorldDigsDropped);
		map.put("inventory_auto_closed", inventoryAutoClosed);
		map.put("teleports_snapped", teleportsSnapped);
		map.put("abandoned_digs_aborted", abandonedDigsAborted);
		return map;
	}

	// ---- 0. Idle hotbar slot switch pruning (from pre-pass plan) ----

	private List<Packet<?>> pruneIdleSlotSwitches(List<Packet<?>> packets) {
		List<Packet<?>> out = null;
		for (int i = 0; i < packets.size(); i++) {
			Packet<?> packet = packets.get(i);
			if (packet instanceof ServerboundSetCarriedItemPacket carried) {
				int ordinal = slotSwitchOrdinal++;
				if (!slotPlan.shouldKeep(ordinal, carried.getSlot())) {
					if (out == null) {
						out = new ArrayList<>(packets.subList(0, i));
					}
					idleSlotSwitchesDropped++;
					continue;
				}
			}
			if (out != null) {
				out.add(packet);
			}
		}
		return out == null ? packets : out;
	}

	// ---- 1. Out-of-world / impossible-reach digging ----

	private List<Packet<?>> filterOutOfWorldDigs(List<Packet<?>> packets, Context ctx) {
		List<Packet<?>> out = null;
		for (int i = 0; i < packets.size(); i++) {
			Packet<?> packet = packets.get(i);
			if (isDroppedDig(packet, ctx)) {
				if (out == null) {
					out = new ArrayList<>(packets.subList(0, i));
				}
				outOfWorldDigsDropped++;
			} else if (out != null) {
				out.add(packet);
			}
		}
		return out == null ? packets : out;
	}

	private static boolean isDroppedDig(Packet<?> packet, Context ctx) {
		if (!(packet instanceof ServerboundPlayerActionPacket action)) {
			return false;
		}
		return switch (action.getAction()) {
			case START_DESTROY_BLOCK, CHANGE_DESTROY_DIRECTION, STOP_DESTROY_BLOCK -> isOutOfWorldOrFar(action.getPos(), ctx);
			case ABORT_DESTROY_BLOCK -> !ctx.digging() && isOutOfWorldOrFar(action.getPos(), ctx);
			default -> false;
		};
	}

	private static boolean isOutOfWorldOrFar(BlockPos pos, Context ctx) {
		int y = pos.getY();
		return y < ctx.minY() || y >= ctx.maxY() || pos.distToCenterSqr(ctx.eyePos()) > MAX_DIG_REACH_SQ;
	}

	// ---- 2. 1-tick rotate & rotate-back suppression ----

	private List<Packet<?>> suppressRotationFlicks(List<Packet<?>> current, List<Packet<?>> next) {
		Rotation lastHere = lastRotation(current);
		if (lastHere == null) {
			return current;
		}
		Rotation prev = prevRot;
		if (prev == null) {
			prevRot = lastHere;
			return current;
		}
		Rotation nextRot = firstRotation(next);
		if (nextRot != null && angularDistance(lastHere, prev) >= FLICK_MIN_DEG && angularDistance(nextRot, prev) <= FLICK_RETURN_MAX_DEG) {
			Rotation suppressed = midpoint(prev, nextRot);
			flicksSuppressed++;
			prevRot = suppressed;
			return replaceRotations(current, suppressed);
		}
		// Same-tick flick-and-return: earlier move packet jumped >=30 deg, final move packet returned <=15 deg
		List<Packet<?>> cleaned = suppressSameTickFlick(current, prev, lastHere);
		prevRot = lastHere;
		return cleaned;
	}

	private List<Packet<?>> suppressSameTickFlick(List<Packet<?>> current, Rotation prev, Rotation lastHere) {
		if (angularDistance(lastHere, prev) > FLICK_RETURN_MAX_DEG) {
			return current;
		}
		List<Packet<?>> out = null;
		for (int i = 0; i < current.size(); i++) {
			Packet<?> p = current.get(i);
			if (p instanceof ServerboundMovePlayerPacket move && move.hasRotation()) {
				Rotation r = new Rotation(move.getYRot(0), move.getXRot(0));
				if (angularDistance(r, prev) >= FLICK_MIN_DEG) {
					if (out == null) {
						out = new ArrayList<>(current.subList(0, i));
					}
					out.add(withRotation(move, prev));
					flicksSuppressed++;
					continue;
				}
			}
			if (out != null) {
				out.add(p);
			}
		}
		return out == null ? current : out;
	}

	private static List<Packet<?>> replaceRotations(List<Packet<?>> packets, Rotation target) {
		List<Packet<?>> out = new ArrayList<>(packets.size());
		for (Packet<?> p : packets) {
			if (p instanceof ServerboundMovePlayerPacket move && move.hasRotation()) {
				out.add(withRotation(move, target));
			} else {
				out.add(p);
			}
		}
		return out;
	}

	private static ServerboundMovePlayerPacket withRotation(ServerboundMovePlayerPacket move, Rotation target) {
		if (move.hasPosition()) {
			return new ServerboundMovePlayerPacket.PosRot(move.getX(0), move.getY(0), move.getZ(0),
				target.yaw(), target.pitch(), move.isOnGround(), move.horizontalCollision());
		}
		return new ServerboundMovePlayerPacket.Rot(target.yaw(), target.pitch(), move.isOnGround(), move.horizontalCollision());
	}

	private static @Nullable Rotation firstRotation(List<Packet<?>> packets) {
		for (Packet<?> p : packets) {
			if (p instanceof ServerboundMovePlayerPacket move && move.hasRotation()) {
				return new Rotation(move.getYRot(0), move.getXRot(0));
			}
		}
		return null;
	}

	private static @Nullable Rotation lastRotation(List<Packet<?>> packets) {
		for (int i = packets.size() - 1; i >= 0; i--) {
			if (packets.get(i) instanceof ServerboundMovePlayerPacket move && move.hasRotation()) {
				return new Rotation(move.getYRot(0), move.getXRot(0));
			}
		}
		return null;
	}

	private static Rotation midpoint(Rotation a, Rotation b) {
		return new Rotation(Mth.rotLerp(0.5F, a.yaw(), b.yaw()), Mth.lerp(0.5F, a.pitch(), b.pitch()));
	}

	static double angularDistance(Rotation a, Rotation b) {
		double dy = Mth.wrapDegrees(a.yaw() - b.yaw());
		double dp = a.pitch() - b.pitch();
		return Math.hypot(dy, dp);
	}

	// ---- 3. Offhand-swap airplace -> main-hand place without swap ----

	private List<Packet<?>> rewriteOffhandAirplace(List<Packet<?>> current, List<Packet<?>> next) {
		List<Packet<?>> work = current;
		if (dropNextOffhandSwap) {
			dropNextOffhandSwap = false;
			int idx = findLeadingOffhandSwap(work);
			if (idx >= 0) {
				work = new ArrayList<>(work);
				work.remove(idx);
			}
		}
		List<Packet<?>> out = null;
		int i = 0;
		while (i < work.size()) {
			if (isOffhandSwap(work.get(i))) {
				int close = findMatchingSwap(work, i + 1);
				if (close > i && hasOffhandUse(work, i + 1, close)) {
					if (out == null) {
						out = new ArrayList<>(work.subList(0, i));
					}
					for (int k = i + 1; k < close; k++) {
						out.add(toMainHand(work.get(k)));
					}
					offhandAirplacesRewritten++;
					i = close + 1;
					continue;
				}
				if (close < 0 && hasOffhandUse(work, i + 1, work.size()) && findLeadingOffhandSwap(next) >= 0) {
					if (out == null) {
						out = new ArrayList<>(work.subList(0, i));
					}
					for (int k = i + 1; k < work.size(); k++) {
						out.add(toMainHand(work.get(k)));
					}
					dropNextOffhandSwap = true;
					offhandAirplacesRewritten++;
					return out;
				}
			}
			if (out != null) {
				out.add(work.get(i));
			}
			i++;
		}
		return out == null ? work : out;
	}

	private static boolean isOffhandSwap(Packet<?> packet) {
		return packet instanceof ServerboundPlayerActionPacket action
			&& action.getAction() == ServerboundPlayerActionPacket.Action.SWAP_ITEM_WITH_OFFHAND;
	}

	private static int findMatchingSwap(List<Packet<?>> packets, int from) {
		for (int i = from; i < packets.size(); i++) {
			if (isOffhandSwap(packets.get(i))) {
				return i;
			}
		}
		return -1;
	}

	private static int findLeadingOffhandSwap(List<Packet<?>> packets) {
		for (int i = 0; i < packets.size(); i++) {
			Packet<?> p = packets.get(i);
			if (isOffhandSwap(p)) {
				return i;
			}
			if (p instanceof ServerboundUseItemOnPacket use && use.hand() == InteractionHand.OFF_HAND) {
				return -1;
			}
		}
		return -1;
	}

	private static boolean hasOffhandUse(List<Packet<?>> packets, int from, int to) {
		for (int i = from; i < to; i++) {
			Packet<?> p = packets.get(i);
			if (p instanceof ServerboundUseItemOnPacket use && use.hand() == InteractionHand.OFF_HAND) {
				return true;
			}
		}
		return false;
	}

	private static Packet<?> toMainHand(Packet<?> packet) {
		if (packet instanceof ServerboundUseItemOnPacket use && use.hand() == InteractionHand.OFF_HAND) {
			return new ServerboundUseItemOnPacket(InteractionHand.MAIN_HAND, use.hitResult(), use.sequence());
		}
		if (packet instanceof ServerboundUseItemPacket use && use.hand() == InteractionHand.OFF_HAND) {
			return new ServerboundUseItemPacket(InteractionHand.MAIN_HAND, use.sequence(), use.yRot(), use.xRot());
		}
		return packet;
	}

	// ---- 4. Silent hotbar swap expansion -> explicit fast swap + hand snap ----

	private record SwapOutcome(List<Packet<?>> packets, boolean snapMainHand) {
	}

	private SwapOutcome expandSilentSwaps(List<Packet<?>> current, List<Packet<?>> next) {
		List<Packet<?>> work = current;
		boolean snap = false;
		if (deferredSwapBack != null) {
			if (!startsWithSlotSwitch(work)) {
				work = new ArrayList<>(work.size() + 1);
				work.add(deferredSwapBack);
				work.addAll(current);
				snap = true;
			}
			deferredSwapBack = null;
		}
		int firstSlotIdx = -1;
		int lastSlotIdx = -1;
		int slotCount = 0;
		for (int i = 0; i < work.size(); i++) {
			if (work.get(i) instanceof ServerboundSetCarriedItemPacket) {
				if (firstSlotIdx < 0) {
					firstSlotIdx = i;
				}
				lastSlotIdx = i;
				slotCount++;
			}
		}
		if (slotCount >= 2 && !hasWorldAction(work, lastSlotIdx + 1, work.size()) && hasWorldAction(work, firstSlotIdx + 1, lastSlotIdx)) {
			ServerboundSetCarriedItemPacket restore = (ServerboundSetCarriedItemPacket) work.get(lastSlotIdx);
			int priorSlot = previousSlotBefore(work, lastSlotIdx);
			if (priorSlot >= 0 && priorSlot != restore.getSlot()) {
				List<Packet<?>> expanded = new ArrayList<>(work.size() - 1);
				expanded.addAll(work.subList(0, lastSlotIdx));
				expanded.addAll(work.subList(lastSlotIdx + 1, work.size()));
				deferredSwapBack = restore;
				silentSwapsExpanded++;
				return new SwapOutcome(expanded, true);
			}
		}
		// Snap main-hand visual whenever a kept slot switch acts in the same tick, so the
		// placed/used item is immediately held at full height instead of dipping the previous item.
		if (slotCount >= 1 && hasWorldAction(work, firstSlotIdx + 1, work.size())) {
			snap = true;
		}
		return new SwapOutcome(work, snap);
	}

	private static int previousSlotBefore(List<Packet<?>> packets, int beforeIdx) {
		for (int i = beforeIdx - 1; i >= 0; i--) {
			if (packets.get(i) instanceof ServerboundSetCarriedItemPacket carried) {
				return carried.getSlot();
			}
		}
		return -1;
	}

	private boolean startsWithSlotSwitch(List<Packet<?>> packets) {
		for (Packet<?> p : packets) {
			if (p instanceof ServerboundSetCarriedItemPacket) {
				return true;
			}
			if (isWorldAction(p) || p instanceof ServerboundPunchPacket || p instanceof ServerboundContainerClickPacket) {
				return false;
			}
		}
		return false;
	}

	private static boolean hasWorldAction(List<Packet<?>> packets, int from, int to) {
		for (int i = from; i < to; i++) {
			if (isWorldAction(packets.get(i))) {
				return true;
			}
		}
		return false;
	}

	private static boolean isWorldAction(Packet<?> p) {
		return p instanceof ServerboundUseItemOnPacket
			|| p instanceof ServerboundUseItemPacket
			|| p instanceof ServerboundAttackPacket
			|| p instanceof ServerboundInteractPacket
			|| p instanceof ServerboundPlayerActionPacket;
	}

	// ---- 5. Movement / rotation / in-world activity detection ----

	private boolean detectActivity(List<Packet<?>> packets) {
		boolean moved = false;
		boolean rotated = false;
		boolean acted = false;
		for (Packet<?> p : packets) {
			if (p instanceof ServerboundMovePlayerPacket move) {
				if (move.hasPosition()) {
					Vec3 pos = new Vec3(move.getX(0), move.getY(0), move.getZ(0));
					if (prevPos != null && pos.distanceToSqr(prevPos) > MOVE_EPS_SQ) {
						moved = true;
					}
					prevPos = pos;
				}
				if (move.hasRotation()) {
					Rotation rot = new Rotation(move.getYRot(0), move.getXRot(0));
					if (prevActivityRot != null && angularDistance(rot, prevActivityRot) > ROT_EPS_DEG) {
						rotated = true;
					}
					prevActivityRot = rot;
				}
			} else if (p instanceof ServerboundMoveVehiclePacket veh) {
				Vec3 pos = veh.movingTo().position();
				if (prevVehiclePos != null && pos.distanceToSqr(prevVehiclePos) > MOVE_EPS_SQ) {
					moved = true;
				}
				prevVehiclePos = pos;
			} else if (isWorldAction(p)) {
				acted = true;
			}
		}
		return moved || rotated || acted;
	}

	private static boolean hasClick0(List<Packet<?>> packets) {
		for (Packet<?> p : packets) {
			if (p instanceof ServerboundContainerClickPacket click && click.containerId() == 0) {
				return true;
			}
		}
		return false;
	}
}
