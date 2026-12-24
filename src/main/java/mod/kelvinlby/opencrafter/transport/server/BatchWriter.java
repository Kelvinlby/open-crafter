package mod.kelvinlby.opencrafter.transport.server;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.util.function.BooleanSupplier;

/**
 * Drains an {@link Outbox} into a {@link SocketChannel} using a reusable direct byte buffer
 * to coalesce small messages into fewer syscalls. Single writer thread only.
 */
final class BatchWriter {
	private static final int WRITE_BATCH_BYTES = 256 * 1024;

	private final SocketChannel channel;
	private final Outbox outbox;
	private final ByteBuffer batch = ByteBuffer.allocateDirect(WRITE_BATCH_BYTES);
	private byte[] carried;

	BatchWriter(SocketChannel channel, Outbox outbox) {
		this.channel = channel;
		this.outbox = outbox;
	}

	void run(BooleanSupplier isOpen) throws IOException {
		while (isOpen.getAsBoolean()) {
			if (carried == null) {
				outbox.awaitWork();
			}
			flushNextBatch();
		}
	}

	private void flushNextBatch() throws IOException {
		batch.clear();
		carried = fillBatch(carried);
		batch.flip();
		if (batch.hasRemaining()) {
			writeFully(batch);
		} else if (carried != null) {
			writeFully(ByteBuffer.wrap(carried));
			carried = null;
		}
	}

	/** Packs queued frames into {@link #batch}; returns the first frame that did not fit. */
	private byte[] fillBatch(byte[] first) {
		byte[] next = first != null ? first : outbox.poll();
		while (next != null) {
			if (next.length > batch.remaining()) {
				return next;
			}
			batch.put(next);
			next = outbox.poll();
		}
		byte[] frame = outbox.takeLatestFrame();
		if (frame == null) {
			return null;
		}
		if (frame.length > batch.remaining()) {
			return frame;
		}
		batch.put(frame);
		return null;
	}

	private void writeFully(ByteBuffer buffer) throws IOException {
		while (buffer.hasRemaining()) {
			channel.write(buffer);
		}
	}
}
