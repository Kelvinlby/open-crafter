package mod.kelvinlby.opencrafter.encoder.output;

import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.ByteChannel;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Streams captured replay frames directly over a local {@link ByteChannel} without disk I/O or
 * video encoding. Backpressure from the consumer naturally paces the Minecraft replay loop through
 * the bounded frame queue.
 */
public final class StreamFrameSink implements FrameSink {
	private static final int QUEUE_FRAMES = 4;
	private static final int SCRATCH_BYTES = 256 * 1024;
	private static final CapturedFrame END = new CapturedFrame(-1, -1, List.of(), Map.of(), Map.of());

	private final ByteChannel channel;
	private final boolean rgbAlpha;
	private final BlockingQueue<CapturedFrame> queue = new ArrayBlockingQueue<>(QUEUE_FRAMES);
	private final DirectBufferPool pool = new DirectBufferPool(QUEUE_FRAMES + 4);
	private final byte[] scratch = new byte[SCRATCH_BYTES];
	private final byte[] rgbScratch = new byte[(SCRATCH_BYTES / 4) * 3];
	private final Thread thread;
	private volatile boolean cancelled;
	private volatile boolean closed;
	private volatile @Nullable Throwable failure;
	private volatile long written;

	public StreamFrameSink(ByteChannel channel, boolean rgbAlpha) {
		this.channel = channel;
		this.rgbAlpha = rgbAlpha;
		this.thread = Thread.ofPlatform().name("open-crafter-stream-writer").daemon().start(this::run);
	}

	@Override
	public ByteBuffer borrow(String stream, int bytes) {
		return pool.borrow(stream, bytes);
	}

	@Override
	public void release(Map<String, ByteBuffer> streams) {
		pool.giveBackAll(streams);
	}

	@Override
	public void submit(CapturedFrame frame) {
		if (cancelled) {
			returnBuffers(frame);
			return;
		}
		if (failure != null) {
			returnBuffers(frame);
			rethrowFailure();
		}
		try {
			while (!queue.offer(frame, 10, TimeUnit.MILLISECONDS)) {
				if (cancelled) {
					returnBuffers(frame);
					return;
				}
				if (failure != null) {
					returnBuffers(frame);
					rethrowFailure();
				}
			}
		} catch (InterruptedException e) {
			returnBuffers(frame);
			Thread.currentThread().interrupt();
			throw new IllegalStateException("Interrupted while queueing streamed frame", e);
		}
		if (cancelled || failure != null) {
			if (queue.remove(frame)) {
				returnBuffers(frame);
			}
			if (!cancelled) {
				rethrowFailure();
			}
		}
	}

	/** Aborts the current episode early: drops buffered frames so the writer stops promptly. */
	public void cancel() {
		cancelled = true;
		drainQueue();
	}

	@Override
	public boolean cancelled() {
		return cancelled;
	}

	@Override
	public long written() {
		return written;
	}

	@Override
	public void close() throws IOException {
		if (closed) {
			return;
		}
		closed = true;
		try {
			while (thread.isAlive() && !queue.offer(END, 10, TimeUnit.MILLISECONDS)) {
				if (cancelled || failure != null) {
					drainQueue();
				}
			}
			thread.join();
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IOException("Interrupted while finishing frame stream", e);
		}
		drainQueue();
		if (!cancelled) {
			Throwable err = failure;
			if (err instanceof IOException io) {
				throw io;
			}
			if (err != null) {
				throw new IOException("Frame stream writer failed", err);
			}
		}
	}

	private void run() {
		CapturedFrame current = null;
		try {
			while (true) {
				CapturedFrame next = queue.take();
				if (next == END) {
					return;
				}
				if (cancelled) {
					returnBuffers(next);
					continue;
				}
				current = next;
				StreamProtocol.writeFrame(channel, next, rgbAlpha, scratch, rgbScratch);
				written++;
				current = null;
				returnBuffers(next);
			}
		} catch (Throwable t) {
			failure = t;
			if (current != null) {
				returnBuffers(current);
			}
			drainQueue();
		}
	}

	private void drainQueue() {
		CapturedFrame dropped;
		while ((dropped = queue.poll()) != null) {
			if (dropped != END) {
				returnBuffers(dropped);
			}
		}
	}

	private void returnBuffers(CapturedFrame frame) {
		pool.giveBackAll(frame.streams());
	}

	private void rethrowFailure() {
		Throwable t = failure;
		if (t != null) {
			throw new IllegalStateException("Frame stream writer failed", t);
		}
	}
}
