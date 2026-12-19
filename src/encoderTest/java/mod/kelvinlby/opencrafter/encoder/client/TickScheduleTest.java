package mod.kelvinlby.opencrafter.encoder.client;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

class TickScheduleTest {
	@Test
	void usesTheFastestPacketOnEitherSideAndKeepsFutureTicksQueued() {
		TickSchedule schedule = new TickSchedule();
		for (long time : new long[]{110_000, 150_000, 207_000, 260_000}) {
			schedule.add(new TickGroup(time, List.of()));
		}
		assertArrayEquals(new long[]{100_000, 150_000}, times(schedule.takeUntil(199_999)));
		assertArrayEquals(new long[]{200_000, 250_000}, times(schedule.takeUntil(250_000)));
		assertEquals(List.of(), schedule.takeUntil(Long.MAX_VALUE));
	}

	private static long[] times(List<TickGroup> groups) {
		return groups.stream().mapToLong(TickGroup::micros).toArray();
	}

	@Test
	void jitterIsRemovedAndLagSpikesKept() {
		Random random = new Random(7);
		int ticks = 400;
		long[] sent = new long[ticks];
		for (int k = 0; k < ticks; k++) {
			// The client stalls for 1 s before tick 200, then carries on at 20 Hz.
			sent[k] = 1_000_000 + k * 50_000L + (k >= 200 ? 1_000_000 : 0);
		}
		TickSchedule pending = new TickSchedule();
		for (int k = 0; k < ticks; k++) {
			pending.add(new TickGroup(sent[k] + 20_000 + random.nextInt(40_000), List.of()));
		}
		long[] schedule = times(pending.takeUntil(Long.MAX_VALUE));
		assertEquals(ticks, schedule.length);
		for (int k = 1; k < ticks; k++) {
			long step = schedule[k] - schedule[k - 1];
			if (k == 200) {
				assertEquals(1_050_000, step, 15_000, "the stall stays");
			} else {
				assertEquals(50_000, step, 5_000, "regular ticks are 50 ms apart, give or take the envelope moving");
			}
		}
	}
}
