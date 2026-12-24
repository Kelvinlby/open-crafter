package mod.kelvinlby.opencrafter.encoder.preprocess;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;

/**
 * Keep/drop plan for post-load C2S {@code SetCarriedItem} packets, matched by 0-based ordinal.
 * Produced by {@link Builder} during offline scanning and consumed by {@link SlotPruner.Pass}.
 */
public final class SlotDwellPlan {
	public static final SlotDwellPlan PASSTHROUGH = new SlotDwellPlan(true, new BitSet(), new int[0]);

	private final boolean passthrough;
	private final BitSet kept;
	private final int[] expectedSlots;

	private SlotDwellPlan(boolean passthrough, BitSet kept, int[] expectedSlots) {
		this.passthrough = passthrough;
		this.kept = kept;
		this.expectedSlots = expectedSlots;
	}

	public boolean shouldKeep(int ordinal, int slot) {
		if (passthrough) {
			return true;
		}
		if (ordinal < 0 || ordinal >= expectedSlots.length || expectedSlots[ordinal] != slot) {
			return true;
		}
		return kept.get(ordinal);
	}

	public int totalSwitches() {
		return expectedSlots.length;
	}

	public int keptCount() {
		return kept.cardinality();
	}

	/** Pure builder: records slot dwells and marks which ones performed a main-hand action or totem pop. */
	public static final class Builder {
		private static final class Dwell {
			final int ordinal; // -1 = server/initial, >= 0 = C2S SetCarriedItem ordinal
			final int slot;
			boolean active;

			Dwell(int ordinal, int slot) {
				this.ordinal = ordinal;
				this.slot = slot;
			}
		}

		private final List<Dwell> dwells = new ArrayList<>();
		private final List<Integer> clientSlots = new ArrayList<>();

		public void onServerHeldSlot(int slot) {
			dwells.add(new Dwell(-1, slot));
		}

		public void onClientSlotSwitch(int slot) {
			int ordinal = clientSlots.size();
			clientSlots.add(slot);
			dwells.add(new Dwell(ordinal, slot));
		}

		public void onMainHandAction() {
			if (!dwells.isEmpty()) {
				dwells.getLast().active = true;
			}
		}

		public void onTotemPop() {
			if (!dwells.isEmpty()) {
				dwells.getLast().active = true;
			}
		}

		public SlotDwellPlan build() {
			BitSet kept = new BitSet(clientSlots.size());
			int effectiveSlot = -1;
			for (Dwell dwell : dwells) {
				if (dwell.ordinal < 0) {
					effectiveSlot = dwell.slot;
					continue;
				}
				if (!dwell.active || dwell.slot == effectiveSlot) {
					continue;
				}
				kept.set(dwell.ordinal);
				effectiveSlot = dwell.slot;
			}
			int[] expected = new int[clientSlots.size()];
			for (int i = 0; i < expected.length; i++) {
				expected[i] = clientSlots.get(i);
			}
			return new SlotDwellPlan(false, kept, expected);
		}
	}
}
