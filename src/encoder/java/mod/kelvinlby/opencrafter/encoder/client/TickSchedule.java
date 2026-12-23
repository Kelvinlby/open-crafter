package mod.kelvinlby.opencrafter.encoder.client;

import org.jspecify.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/**
 * Reconstruct the client's 50 ms ticks from server receipt times. The fastest packet on either
 * side sets the local clock offset. A large jump marks a client pause, so use the closer side.
 * The feed already reads three seconds ahead. Keep only its pending ticks and two seconds of
 * history, without decompressing the entire recording first.
 */
final class TickSchedule {
	private static final long TICK_MICROS = 50_000;
	private static final int WINDOW = 40;
	private static final long MAX_JITTER_MICROS = 250_000;

	private final ArrayDeque<TickGroup> pending = new ArrayDeque<>();
	private final long[] history = new long[WINDOW];
	private long index;
	private long lastMicros;

	void add(TickGroup tick) {
		pending.addLast(tick);
	}

	boolean isEmpty() {
		return pending.isEmpty();
	}

	@Nullable TickGroup peekNext() {
		return pending.peekFirst();
	}

	List<TickGroup> peekNext(int maxCount) {
		if (pending.isEmpty() || maxCount <= 0) {
			return List.of();
		}
		List<TickGroup> out = new ArrayList<>(Math.min(maxCount, pending.size()));
		for (TickGroup tick : pending) {
			out.add(tick);
			if (out.size() >= maxCount) {
				break;
			}
		}
		return out;
	}

	List<TickGroup> takeUntil(long micros) {
		List<TickGroup> due = new ArrayList<>();
		while (!pending.isEmpty()) {
			long scheduled = nextMicros();
			if (scheduled > micros) {
				break;
			}
			TickGroup tick = pending.removeFirst();
			history[(int) (index % WINDOW)] = tick.micros() - index * TICK_MICROS;
			index++;
			lastMicros = scheduled;
			due.add(new TickGroup(scheduled, tick.records()));
		}
		return due;
	}

	private long nextMicros() {
		long base = index * TICK_MICROS;
		long received = pending.getFirst().micros();
		long own = received - base;
		long before = own;
		for (int i = 0; i < Math.min(index, WINDOW); i++) {
			before = Math.min(before, history[i]);
		}
		long after = own;
		int ahead = 0;
		for (TickGroup tick : pending) {
			if (ahead > WINDOW) {
				break;
			}
			after = Math.min(after, tick.micros() - base - ahead++ * TICK_MICROS);
		}
		long offset = Math.abs(before - after) <= MAX_JITTER_MICROS ? Math.min(before, after)
			: Math.abs(own - before) < Math.abs(own - after) ? before : after;
		return Math.max(lastMicros, Math.min(received, base + offset));
	}
}
