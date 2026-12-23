package mod.kelvinlby.opencrafter.encoder.preprocess;

import net.minecraft.network.protocol.Packet;

import java.util.List;

/**
 * Read-only, bounded lookahead into upcoming recorded ticks (decoded on demand by the replay session).
 * Offset {@code 0} is the immediate next tick after the current tick.
 */
public interface TickLookahead {
	TickLookahead EMPTY = new TickLookahead() {
		@Override
		public int available() {
			return 0;
		}

		@Override
		public List<Packet<?>> tick(int offset) {
			return List.of();
		}
	};

	/** Maximum number of future ticks available to inspect. */
	int available();

	/** Returns the decoded C2S packets for the future tick at {@code offset} (0 = immediate next tick). */
	List<Packet<?>> tick(int offset);

	/** Convenience wrapper over an already-decoded list of future ticks (primarily for tests). */
	static TickLookahead of(List<List<Packet<?>>> ticks) {
		if (ticks.isEmpty()) {
			return EMPTY;
		}
		return new TickLookahead() {
			@Override
			public int available() {
				return ticks.size();
			}

			@Override
			public List<Packet<?>> tick(int offset) {
				return offset >= 0 && offset < ticks.size() ? ticks.get(offset) : List.of();
			}
		};
	}
}
