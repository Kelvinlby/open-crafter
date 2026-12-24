package mod.kelvinlby.opencrafter.encoder.client;

import mod.kelvinlby.opencrafter.encoder.config.EncodeConfig;
import mod.kelvinlby.opencrafter.encoder.config.Job;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FramePacerTest {
	@Test
	void evaluatesSectionsTouchedAfterS2CDeliveryAndNotWhileSettling() {
		EncodeConfig config = new EncodeConfig();
		config.fps = 20;
		config.chunkSettleFrames = 3;
		Job job = new Job("test", "in.mcrec", "in.mcrec", "out", config, null);
		VirtualClock clock = new VirtualClock();
		ReplayStats stats = new ReplayStats();
		AtomicBoolean meshed = new AtomicBoolean(true);
		FramePacer pacer = new FramePacer(null, job, clock, stats, meshed::get);
		pacer.start(0);

		List<String> order = new ArrayList<>();
		AtomicBoolean sectionsTouched = new AtomicBoolean(false);
		AtomicInteger takeCalls = new AtomicInteger();

		// S2C delivery during frame 1 touches chunk sections; FramePacer must observe it AFTER deliverAtMicros.
		pacer.resetLoopFlags();
		pacer.stepPlaying(
			() -> {
				order.add("takeSectionsTouched");
				takeCalls.incrementAndGet();
				return sectionsTouched.getAndSet(false);
			},
			micros -> {
				order.add("deliverAt:" + micros);
				sectionsTouched.set(true);
			}
		);

		assertEquals(List.of("deliverAt:50000", "takeSectionsTouched"), order);
		assertEquals(1, takeCalls.get());
		assertTrue(pacer.frameDue(), "Frame should wait for chunk settling when S2C delivery touched sections");
		assertFalse(pacer.capturingThisLoop(), "Must not capture on the same loop that touched sections");

		// Next loop finishes settling without advancing or re-polling takeSectionsTouched.
		pacer.resetLoopFlags();
		pacer.stepPlaying(
			() -> {
				takeCalls.incrementAndGet();
				return true;
			},
			micros -> order.add("unexpectedDeliver:" + micros)
		);
		assertEquals(1, takeCalls.get(), "Must not poll takeSectionsTouched while settling");
		assertFalse(pacer.frameDue());
		assertTrue(pacer.capturingThisLoop());
		assertEquals(2, order.size());
	}

	@Test
	void doesNotConsumeSectionsTouchedDuringUnselectedSeekFrames() {
		EncodeConfig config = new EncodeConfig();
		config.fps = 20;
		config.startSeconds = 0.1; // skipFrames = 2
		config.chunkSettleFrames = 2;
		Job job = new Job("seek", "in.mcrec", "in.mcrec", "out", config, null);
		VirtualClock clock = new VirtualClock();
		ReplayStats stats = new ReplayStats();
		FramePacer pacer = new FramePacer(null, job, clock, stats, () -> true);
		pacer.start(0);

		AtomicBoolean sectionsTouched = new AtomicBoolean(false);
		AtomicInteger takeCalls = new AtomicInteger();

		// Frames 1 and 2 are skipped (unselected): takeSectionsTouched must not be called, so touched stays latched.
		for (int i = 0; i < 2; i++) {
			pacer.resetLoopFlags();
			pacer.stepPlaying(
				() -> {
					takeCalls.incrementAndGet();
					return sectionsTouched.getAndSet(false);
				},
				micros -> sectionsTouched.set(true)
			);
			assertFalse(pacer.capturingThisLoop());
			assertFalse(pacer.frameDue());
		}
		assertEquals(0, takeCalls.get(), "Unselected seek frames must not consume sectionsTouched");
		assertTrue(sectionsTouched.get(), "sectionsTouched from seek must remain latched until first selected frame");

		// Frame 3 is the first selected frame (even if frame 3 itself touches nothing, latched flag triggers settle).
		pacer.resetLoopFlags();
		pacer.stepPlaying(
			() -> {
				takeCalls.incrementAndGet();
				return sectionsTouched.getAndSet(false);
			},
			micros -> {
			}
		);
		assertEquals(1, takeCalls.get());
		assertTrue(pacer.frameDue());
		assertFalse(pacer.capturingThisLoop());
	}
}
