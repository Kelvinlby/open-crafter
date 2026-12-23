package mod.kelvinlby.opencrafter.encoder.preprocess;

import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemOnPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemPacket;
import net.minecraft.world.InteractionHand;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Rewrites Grim offhand-swap airplace ({@code SWAP_ITEM_WITH_OFFHAND} + {@code UseItemOn(OFF_HAND)}
 * + {@code SWAP_ITEM_WITH_OFFHAND}) into direct {@code MAIN_HAND} placement without swapping.
 */
public final class OffhandAirplaceRewriter implements PreprocessPass {
	private boolean dropNextOffhandSwap;
	private long rewritten;

	@Override
	public void reset() {
		dropNextOffhandSwap = false;
	}

	@Override
	public List<Packet<?>> process(List<Packet<?>> current, PreprocessContext ctx) {
		if (current.isEmpty()) {
			return current;
		}
		List<Packet<?>> next = firstNonEmpty(ctx.lookahead());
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
					rewritten++;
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
					rewritten++;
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

	@Override
	public void collectStats(Map<String, Long> out) {
		out.put("offhand_airplaces_rewritten", rewritten);
	}

	private static List<Packet<?>> firstNonEmpty(TickLookahead lookahead) {
		int n = lookahead.available();
		for (int i = 0; i < n; i++) {
			List<Packet<?>> tick = lookahead.tick(i);
			if (!tick.isEmpty()) {
				return tick;
			}
		}
		return List.of();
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
}
