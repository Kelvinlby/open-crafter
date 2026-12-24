package mod.kelvinlby.opencrafter.encoder.output;

import mod.kelvinlby.opencrafter.api.frame.DType;
import mod.kelvinlby.opencrafter.api.frame.StreamSpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.ByteChannel;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StreamProtocolTest {
	@Test
	void streamsFramesWithAlphaStrippedAndExactFloatStreamsOverTcp() throws Exception {
		try (ServerSocketChannel server = ServerSocketChannel.open()) {
			server.bind(new InetSocketAddress("127.0.0.1", 0));
			int port = ((InetSocketAddress) server.getLocalAddress()).getPort();
			CompletableFuture<SocketChannel> accepted = CompletableFuture.supplyAsync(() -> {
				try {
					return server.accept();
				} catch (IOException e) {
					throw new RuntimeException(e);
				}
			});
			try (SocketChannel client = StreamProtocol.connect("tcp:127.0.0.1:" + port);
				 SocketChannel peer = accepted.get(5, TimeUnit.SECONDS)) {
				verifyFrameExchange(client, peer);
			}
		}
	}

	@Test
	void supportsFullDuplexSimultaneousReadAndWriteOnUnixSocket(@TempDir Path temp) throws Exception {
		Path sock = temp.resolve("stream.sock");
		try (ServerSocketChannel server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
			server.bind(UnixDomainSocketAddress.of(sock));
			CompletableFuture<SocketChannel> accepted = CompletableFuture.supplyAsync(() -> {
				try {
					return server.accept();
				} catch (IOException e) {
					throw new RuntimeException(e);
				}
			});
			try (SocketChannel client = StreamProtocol.connect("unix:" + sock);
				 SocketChannel peer = accepted.get(5, TimeUnit.SECONDS)) {
				// Start a blocking reader on client while client simultaneously writes frames (no blockingLock deadlock).
				CompletableFuture<StreamProtocol.Message> incoming = CompletableFuture.supplyAsync(() -> {
					try {
						return StreamProtocol.readMessage(client);
					} catch (IOException e) {
						throw new RuntimeException(e);
					}
				});
				Thread.sleep(30);
				verifyFrameExchange(client, peer);
				StreamProtocol.writeMessage(peer, StreamProtocol.MSG_CANCEL_JOB, new byte[0]);
				StreamProtocol.Message control = incoming.get(5, TimeUnit.SECONDS);
				assertEquals(StreamProtocol.MSG_CANCEL_JOB, control.type());
			}
		}
	}

	private static void verifyFrameExchange(SocketChannel worker, SocketChannel consumer) throws Exception {
		StreamProtocol.writeHandshake(worker);
		StreamProtocol.readHandshake(consumer);

		int width = 3;
		int height = 2;
		StreamSpec rgbSpec = new StreamSpec("rgb", DType.UINT8, 4, width, height);
		StreamSpec depthSpec = new StreamSpec("depth", DType.FLOAT32, 1, width, height);
		StreamSpec occSpec = new StreamSpec("flow_occluded", DType.UINT8, 1, width, height);

		try (StreamFrameSink sink = new StreamFrameSink(worker, false)) {
			ByteBuffer rgba = sink.borrow("rgb", Math.toIntExact(rgbSpec.byteSize()));
			for (int p = 0; p < width * height; p++) {
				rgba.put((byte) (p * 10)).put((byte) (p * 10 + 1)).put((byte) (p * 10 + 2)).put((byte) 255);
			}
			rgba.flip();

			ByteBuffer depth = sink.borrow("depth", Math.toIntExact(depthSpec.byteSize()));
			depth.putFloat(0.0f).putFloat(1.5f).putFloat(Float.POSITIVE_INFINITY)
				.putFloat(12.25f).putFloat(0.0f).putFloat(Float.POSITIVE_INFINITY);
			depth.flip();

			ByteBuffer occ = sink.borrow("flow_occluded", Math.toIntExact(occSpec.byteSize()));
			occ.put(new byte[]{0, 1, 0, 1, 1, 0}).flip();

			Map<String, ByteBuffer> streams = new LinkedHashMap<>();
			streams.put("rgb", rgba);
			streams.put("depth", depth);
			streams.put("flow_occluded", occ);
			sink.submit(new FrameSink.CapturedFrame(7L, 123456L, List.of(rgbSpec, depthSpec, occSpec), streams,
				Map.of("index", 7, "replay", Map.of("yaw", 45.5))));
		}

		StreamProtocol.Message msg = StreamProtocol.readMessage(consumer);
		assertEquals(StreamProtocol.MSG_FRAME, msg.type());

		ByteBuffer buf = ByteBuffer.wrap(msg.payload()).order(ByteOrder.BIG_ENDIAN);
		assertEquals(7L, buf.getLong());
		assertEquals(123456L, buf.getLong());
		int metaLen = buf.getInt();
		byte[] metaBytes = new byte[metaLen];
		buf.get(metaBytes);
		String metaJson = new String(metaBytes, StandardCharsets.UTF_8);
		assertTrue(metaJson.contains("\"yaw\":45.5"));
		assertEquals(3, buf.getShort());

		// Stream 0: rgb stripped to 3 channels
		assertEquals("rgb", readShortString(buf));
		assertEquals("u1", readByteString(buf));
		assertEquals(height, buf.getInt());
		assertEquals(width, buf.getInt());
		assertEquals(3, buf.getShort());
		byte[] rgbBytes = new byte[buf.getInt()];
		buf.get(rgbBytes);
		assertArrayEquals(new byte[]{0, 1, 2, 10, 11, 12, 20, 21, 22, 30, 31, 32, 40, 41, 42, 50, 51, 52}, rgbBytes);

		// Stream 1: depth float32 little-endian with +inf and 0.0
		assertEquals("depth", readShortString(buf));
		assertEquals("f4", readByteString(buf));
		assertEquals(height, buf.getInt());
		assertEquals(width, buf.getInt());
		assertEquals(1, buf.getShort());
		byte[] depthBytes = new byte[buf.getInt()];
		buf.get(depthBytes);
		ByteBuffer depthLe = ByteBuffer.wrap(depthBytes).order(ByteOrder.LITTLE_ENDIAN);
		assertEquals(0.0f, depthLe.getFloat());
		assertEquals(1.5f, depthLe.getFloat());
		assertEquals(Float.POSITIVE_INFINITY, depthLe.getFloat());
		assertEquals(12.25f, depthLe.getFloat());

		// Stream 2: flow_occluded tagged as numpy bool ("?")
		assertEquals("flow_occluded", readShortString(buf));
		assertEquals("?", readByteString(buf));
		assertEquals(height, buf.getInt());
		assertEquals(width, buf.getInt());
		assertEquals(1, buf.getShort());
		byte[] occBytes = new byte[buf.getInt()];
		buf.get(occBytes);
		assertArrayEquals(new byte[]{0, 1, 0, 1, 1, 0}, occBytes);
	}

	@Test
	void writerFailurePropagatesOnCloseWithoutMarkingCancelledAndReturnsPooledBuffers() throws Exception {
		CountDownLatch writeStarted = new CountDownLatch(1);
		CountDownLatch allowFail = new CountDownLatch(1);
		ByteChannel failing = new ByteChannel() {
			private final AtomicBoolean open = new AtomicBoolean(true);

			@Override
			public int read(ByteBuffer dst) {
				return -1;
			}

			@Override
			public int write(ByteBuffer src) throws IOException {
				writeStarted.countDown();
				try {
					allowFail.await(5, TimeUnit.SECONDS);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
				}
				throw new IOException("simulated broken pipe");
			}

			@Override
			public boolean isOpen() {
				return open.get();
			}

			@Override
			public void close() {
				open.set(false);
			}
		};

		StreamSpec spec = new StreamSpec("depth", DType.FLOAT32, 1, 2, 2);
		int bytes = Math.toIntExact(spec.byteSize());
		StreamFrameSink sink = new StreamFrameSink(failing, false);

		ByteBuffer buf0 = sink.borrow("depth", bytes);
		sink.submit(new FrameSink.CapturedFrame(0, 0, List.of(spec), Map.of("depth", buf0), Map.of()));
		assertTrue(writeStarted.await(5, TimeUnit.SECONDS), "Writer should start writing frame 0");

		// Enqueue a second frame while frame 0 is blocked in write(), then let write() throw.
		ByteBuffer buf1 = sink.borrow("depth", bytes);
		sink.submit(new FrameSink.CapturedFrame(1, 50_000, List.of(spec), Map.of("depth", buf1), Map.of()));
		allowFail.countDown();

		IOException thrown = assertThrows(IOException.class, sink::close);
		assertTrue(thrown.getMessage().contains("simulated broken pipe"), thrown.getMessage());
		assertFalse(sink.cancelled(), "Writer failure must not be misclassified as explicit cancellation");

		// Both buffers (in-flight frame 0 and queued frame 1) must have been returned to the pool.
		ByteBuffer reborrowedA = sink.borrow("depth", bytes);
		ByteBuffer reborrowedB = sink.borrow("depth", bytes);
		assertTrue((reborrowedA == buf0 && reborrowedB == buf1) || (reborrowedA == buf1 && reborrowedB == buf0),
			"Expected both in-flight and queued buffers to be returned to DirectBufferPool on writer failure");

		// Direct release() also returns unused buffers back to the pool.
		sink.release(Map.of("depth", reborrowedA));
		assertSame(reborrowedA, sink.borrow("depth", bytes));
	}

	private static String readShortString(ByteBuffer buf) {
		byte[] bytes = new byte[buf.getShort() & 0xffff];
		buf.get(bytes);
		return new String(bytes, StandardCharsets.UTF_8);
	}

	private static String readByteString(ByteBuffer buf) {
		byte[] bytes = new byte[buf.get() & 0xff];
		buf.get(bytes);
		return new String(bytes, StandardCharsets.US_ASCII);
	}
}
