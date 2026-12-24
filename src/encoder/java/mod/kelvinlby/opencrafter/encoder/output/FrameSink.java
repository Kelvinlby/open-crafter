package mod.kelvinlby.opencrafter.encoder.output;

import mod.kelvinlby.opencrafter.api.frame.StreamSpec;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Map;

/**
 * Consumer of captured replay frames, either writing an offline episode to disk
 * ({@link EpisodeWriter}) or streaming raw frames over a local socket ({@link StreamFrameSink}).
 */
public interface FrameSink extends AutoCloseable {
	/** One captured frame with its stream specs, raw pixel/array buffers and metadata. */
	record CapturedFrame(long index, long captureNanos, List<StreamSpec> specs,
						 Map<String, ByteBuffer> streams, Map<String, Object> meta) {
	}

	/** Borrows a direct little-endian buffer for one frame of a stream. */
	ByteBuffer borrow(String stream, int bytes);

	/** Returns unused buffers (for example when a frame slot is aborted before commit). */
	default void release(Map<String, ByteBuffer> streams) {
	}

	/** Queues a frame for writing or streaming; may block for backpressure. */
	void submit(CapturedFrame frame);

	/** Number of frames written or sent so far. */
	long written();

	/** True when the consumer asked to stop the current episode early. */
	default boolean cancelled() {
		return false;
	}

	@Override
	void close() throws IOException;
}
