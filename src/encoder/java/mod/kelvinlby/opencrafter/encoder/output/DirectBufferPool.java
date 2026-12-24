package mod.kelvinlby.opencrafter.encoder.output;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayDeque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Thread-safe per-stream pool of reusable direct little-endian {@link ByteBuffer}s. */
public final class DirectBufferPool {
	private final int maxPerStream;
	private final Map<String, ArrayDeque<ByteBuffer>> pools = new ConcurrentHashMap<>();

	public DirectBufferPool(int maxPerStream) {
		this.maxPerStream = Math.max(1, maxPerStream);
	}

	public ByteBuffer borrow(String stream, int bytes) {
		ArrayDeque<ByteBuffer> free = pools.computeIfAbsent(stream, s -> new ArrayDeque<>());
		ByteBuffer buffer;
		synchronized (free) {
			buffer = free.poll();
		}
		if (buffer == null || buffer.capacity() != bytes) {
			buffer = ByteBuffer.allocateDirect(bytes).order(ByteOrder.LITTLE_ENDIAN);
		}
		return buffer.clear();
	}

	public void giveBack(String stream, ByteBuffer buffer) {
		ArrayDeque<ByteBuffer> free = pools.computeIfAbsent(stream, s -> new ArrayDeque<>());
		synchronized (free) {
			if (free.size() < maxPerStream) {
				free.push(buffer);
			}
		}
	}

	public void giveBackAll(Map<String, ByteBuffer> streams) {
		for (Map.Entry<String, ByteBuffer> entry : streams.entrySet()) {
			giveBack(entry.getKey(), entry.getValue());
		}
	}
}
