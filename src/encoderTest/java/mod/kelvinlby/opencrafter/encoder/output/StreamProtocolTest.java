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
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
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
