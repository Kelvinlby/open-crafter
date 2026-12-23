package mod.kelvinlby.opencrafter.encoder.preprocess;

import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ServerboundAttackPacket;
import net.minecraft.network.protocol.game.ServerboundContainerClickPacket;
import net.minecraft.network.protocol.game.ServerboundInteractPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.network.protocol.game.ServerboundPunchPacket;
import net.minecraft.network.protocol.game.ServerboundSetCarriedItemPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemOnPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemPacket;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Expands same-tick silent hotbar swaps ({@code SetCarriedItem(B) -> act -> SetCarriedItem(A)})
 * by deferring the swap-back to the next tick and requesting a first-person hand snap so the
 * placed or used item is visibly held.
 */
public final class SilentSwapExpander implements PreprocessPass {
	private @Nullable ServerboundSetCarriedItemPacket deferredSwapBack;
	private boolean snapMainHand;
	private long expanded;

	@Override
	public void reset() {
		deferredSwapBack = null;
		snapMainHand = false;
	}

	@Override
	public boolean wantsMainHandSnap() {
		return snapMainHand;
	}

	@Override
	public List<Packet<?>> process(List<Packet<?>> current, PreprocessContext ctx) {
		List<Packet<?>> work = current;
		snapMainHand = false;
		if (deferredSwapBack != null) {
			if (!startsWithSlotSwitch(work)) {
				work = new ArrayList<>(work.size() + 1);
				work.add(deferredSwapBack);
				work.addAll(current);
				snapMainHand = true;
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
				List<Packet<?>> out = new ArrayList<>(work.size() - 1);
				out.addAll(work.subList(0, lastSlotIdx));
				out.addAll(work.subList(lastSlotIdx + 1, work.size()));
				deferredSwapBack = restore;
				snapMainHand = true;
				expanded++;
				return out;
			}
		}
		if (slotCount >= 1 && hasWorldAction(work, firstSlotIdx + 1, work.size())) {
			snapMainHand = true;
		}
		return work;
	}

	@Override
	public void collectStats(Map<String, Long> out) {
		out.put("silent_swaps_expanded", expanded);
	}

	private static int previousSlotBefore(List<Packet<?>> packets, int beforeIdx) {
		for (int i = beforeIdx - 1; i >= 0; i--) {
			if (packets.get(i) instanceof ServerboundSetCarriedItemPacket carried) {
				return carried.getSlot();
			}
		}
		return -1;
	}

	private static boolean startsWithSlotSwitch(List<Packet<?>> packets) {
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
}
