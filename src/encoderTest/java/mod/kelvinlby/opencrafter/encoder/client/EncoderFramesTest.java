package mod.kelvinlby.opencrafter.encoder.client;

import mod.kelvinlby.opencrafter.api.frame.DType;
import mod.kelvinlby.opencrafter.api.frame.FrameSlot;
import mod.kelvinlby.opencrafter.api.frame.StreamSpec;
import mod.kelvinlby.opencrafter.encoder.output.DirectBufferPool;
import mod.kelvinlby.opencrafter.encoder.output.FrameSink;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EncoderFramesTest {
	@AfterEach
	void tearDown() {
		EncoderFrames.INSTANCE.setCapturing(false);
		EncoderFrames.INSTANCE.attach(null);
	}

	@Test
	void acquireReturnsNullWhenDetachedOrCancelledAndAbortReleasesBuffers() {
		StreamSpec spec = new StreamSpec("rgb", DType.UINT8, 4, 2, 2);

		// Detached: late GPU readbacks must get null instead of throwing IllegalStateException.
		EncoderFrames.INSTANCE.attach(null);
		assertNull(EncoderFrames.INSTANCE.acquire(List.of(spec)));

		DirectBufferPool pool = new DirectBufferPool(4);
		AtomicBoolean cancelled = new AtomicBoolean(false);
		AtomicInteger releaseCalls = new AtomicInteger();
		FrameSink sink = new FrameSink() {
			@Override
			public ByteBuffer borrow(String stream, int bytes) {
				return pool.borrow(stream, bytes);
			}

			@Override
			public void release(Map<String, ByteBuffer> streams) {
				releaseCalls.incrementAndGet();
				pool.giveBackAll(streams);
			}

			@Override
			public void submit(CapturedFrame frame) {
			}

			@Override
			public long written() {
				return 0;
			}

			@Override
			public boolean cancelled() {
				return cancelled.get();
			}

			@Override
			public void close() {
			}
		};

		EncoderFrames.INSTANCE.attach(sink);
		FrameSlot slot = EncoderFrames.INSTANCE.acquire(List.of(spec));
		assertNotNull(slot);
		ByteBuffer borrowed = slot.stream("rgb");
		slot.abort();
		assertEquals(1, releaseCalls.get());
		assertSame(borrowed, sink.borrow("rgb", Math.toIntExact(spec.byteSize())),
			"Aborted slot must return borrowed direct buffer to sink pool");

		// Cancelled sink: acquire returns null without borrowing.
		cancelled.set(true);
		assertNull(EncoderFrames.INSTANCE.acquire(List.of(spec)));
	}

	@Test
	void allCapturedFramesPublishedCountsDroppedNoSlotFrames() {
		assertTrue(EncoderCapture.allCapturedFramesPublished(Map.of(
			"frames_captured", 10L,
			"frames_published", 9L,
			"frames_dropped_no_slot", 1L
		)));
		assertFalse(EncoderCapture.allCapturedFramesPublished(Map.of(
			"frames_captured", 10L,
			"frames_published", 9L,
			"frames_dropped_no_slot", 0L
		)));
		assertTrue(EncoderCapture.allCapturedFramesPublished(Map.of(
			"frames_captured", 5L,
			"frames_published", 5L
		)));
	}
}
