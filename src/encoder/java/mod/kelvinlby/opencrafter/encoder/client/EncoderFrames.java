package mod.kelvinlby.opencrafter.encoder.client;

import mod.kelvinlby.opencrafter.api.frame.FramePublisher;
import mod.kelvinlby.opencrafter.api.frame.FrameSlot;
import mod.kelvinlby.opencrafter.api.frame.StreamSpec;
import mod.kelvinlby.opencrafter.encoder.output.FrameSink;
import org.jspecify.annotations.Nullable;

import java.nio.ByteBuffer;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Receives the vision sensor's frames in-process (open-crafter entrypoint {@code open-crafter:frames})
 * and hands them to the active {@link FrameSink} (disk writer or live stream). Lossless: the sensor
 * waits rather than drop a frame.
 */
public final class EncoderFrames implements FramePublisher {
	public static final EncoderFrames INSTANCE = new EncoderFrames();

	private volatile @Nullable FrameSink sink;
	private volatile boolean capturing;

	private EncoderFrames() {
	}

	void attach(@Nullable FrameSink frameSink) {
		sink = frameSink;
	}

	/** Whether the frame about to render is captured (settling frames and loading screens are not). */
	void setCapturing(boolean capture) {
		capturing = capture;
	}

	@Override
	public boolean hasReaders() {
		FrameSink active = sink;
		return capturing && active != null && !active.cancelled();
	}

	@Override
	public boolean lossless() {
		return true;
	}

	@Override
	public @Nullable FrameSlot acquire(List<StreamSpec> streams) {
		FrameSink active = sink;
		if (active == null || active.cancelled()) {
			return null;
		}
		return new Slot(active, List.copyOf(streams));
	}

	private static final class Slot implements FrameSlot {
		private final FrameSink sink;
		private final List<StreamSpec> specs;
		private final Map<String, ByteBuffer> streams = new LinkedHashMap<>();
		private Map<String, Object> meta = Map.of();

		Slot(FrameSink sink, List<StreamSpec> specs) {
			this.sink = sink;
			this.specs = specs;
			for (StreamSpec spec : specs) {
				streams.put(spec.name(), sink.borrow(spec.name(), Math.toIntExact(spec.byteSize())));
			}
		}

		@Override
		public ByteBuffer stream(String name) {
			ByteBuffer buffer = streams.get(name);
			if (buffer == null) {
				throw new IllegalArgumentException("No stream " + name + " in this frame");
			}
			return buffer;
		}

		@Override
		public void setMeta(Map<String, Object> frameMeta) {
			meta = frameMeta;
		}

		@Override
		public void commit(long frameIndex, long captureNanos) {
			sink.submit(new FrameSink.CapturedFrame(frameIndex, captureNanos, specs, streams, meta));
		}

		@Override
		public void abort() {
			sink.release(streams);
			streams.clear();
		}
	}
}
