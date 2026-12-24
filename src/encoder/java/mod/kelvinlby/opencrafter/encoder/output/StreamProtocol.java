package mod.kelvinlby.opencrafter.encoder.output;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import mod.kelvinlby.opencrafter.api.frame.StreamSpec;
import org.jspecify.annotations.Nullable;

import java.io.EOFException;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.ByteChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * Binary framing protocol ({@code OCST} v1) between a persistent streaming replay worker and a
 * local Python consumer over a Unix domain socket ({@code unix:<path>}) or loopback TCP
 * ({@code tcp:<host>:<port>}).
 *
 * <p>Reads and writes go directly through {@link ByteChannel} so simultaneous reader and writer
 * threads on a blocking {@link SocketChannel} never contend on {@code Channels}' shared
 * {@code blockingLock}.
 */
public final class StreamProtocol {
	public static final byte[] HANDSHAKE = {'O', 'C', 'S', 'T', 1, 0, 0, 0};

	// Consumer -> Worker
	public static final byte MSG_START_JOB = 0x01;
	public static final byte MSG_CANCEL_JOB = 0x02;
	public static final byte MSG_SHUTDOWN = 0x03;

	// Worker -> Consumer
	public static final byte MSG_READY = 0x10;
	public static final byte MSG_EPISODE_START = 0x11;
	public static final byte MSG_FRAME = 0x12;
	public static final byte MSG_EPISODE_END = 0x13;
	public static final byte MSG_JOB_ERROR = 0x14;

	private static final int MAX_CONTROL_BYTES = 16 * 1024 * 1024;
	private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().serializeSpecialFloatingPointValues().create();

	private StreamProtocol() {
	}

	public record Message(byte type, byte[] payload) {
		public String payloadText() {
			return new String(payload, StandardCharsets.UTF_8);
		}
	}

	/** Connects to {@code unix:<path>} or {@code tcp:<host>:<port>}. */
	public static SocketChannel connect(String endpoint) throws IOException {
		if (endpoint.startsWith("unix:")) {
			Path path = Path.of(endpoint.substring("unix:".length()));
			SocketChannel channel = SocketChannel.open(StandardProtocolFamily.UNIX);
			channel.connect(UnixDomainSocketAddress.of(path));
			return channel;
		}
		if (endpoint.startsWith("tcp:")) {
			String hostPort = endpoint.substring("tcp:".length());
			int sep = hostPort.lastIndexOf(':');
			if (sep <= 0 || sep == hostPort.length() - 1) {
				throw new IllegalArgumentException("Invalid TCP stream endpoint: " + endpoint);
			}
			String host = hostPort.substring(0, sep);
			int port = Integer.parseInt(hostPort.substring(sep + 1));
			SocketChannel channel = SocketChannel.open(new InetSocketAddress(host, port));
			channel.socket().setTcpNoDelay(true);
			return channel;
		}
		throw new IllegalArgumentException("Unsupported stream endpoint (use unix:<path> or tcp:<host>:<port>): " + endpoint);
	}

	public static void writeHandshake(ByteChannel out) throws IOException {
		writeFully(out, ByteBuffer.wrap(HANDSHAKE));
	}

	public static void readHandshake(ByteChannel in) throws IOException {
		byte[] received = new byte[HANDSHAKE.length];
		readFully(in, ByteBuffer.wrap(received));
		for (int i = 0; i < HANDSHAKE.length; i++) {
			if (received[i] != HANDSHAKE[i]) {
				throw new IOException("Invalid OCST stream handshake");
			}
		}
	}

	public static void writeJson(ByteChannel out, byte type, Object payload) throws IOException {
		writeMessage(out, type, GSON.toJson(payload).getBytes(StandardCharsets.UTF_8));
	}

	public static void writeMessage(ByteChannel out, byte type, byte[] payload) throws IOException {
		ByteBuffer header = ByteBuffer.allocate(5).order(ByteOrder.BIG_ENDIAN);
		header.put(type).putInt(payload.length).flip();
		writeFully(out, header);
		if (payload.length > 0) {
			writeFully(out, ByteBuffer.wrap(payload));
		}
	}

	/** Reads the next framed message, or {@code null} on clean EOF. */
	public static @Nullable Message readMessage(ByteChannel in) throws IOException {
		ByteBuffer header = ByteBuffer.allocate(5).order(ByteOrder.BIG_ENDIAN);
		int first = in.read(header);
		if (first < 0) {
			return null;
		}
		while (header.hasRemaining()) {
			if (in.read(header) < 0) {
				throw new EOFException("Stream ended mid-header");
			}
		}
		header.flip();
		byte type = header.get();
		int length = header.getInt();
		if (length < 0 || length > MAX_CONTROL_BYTES) {
			throw new IOException("Invalid control message length: " + length);
		}
		byte[] payload = new byte[length];
		if (length > 0) {
			readFully(in, ByteBuffer.wrap(payload));
		}
		return new Message(type, payload);
	}

	/**
	 * Writes one {@link #MSG_FRAME} directly to {@code out}.
	 *
	 * <p>When {@code rgbAlpha} is false, 4-channel RGBA {@code rgb} frames are stripped to tightly
	 * packed 3-channel RGB ({@code (H, W, 3) u1}) to cut wire bandwidth by 25% and match
	 * {@code Episode.rgb_frames()}. {@code flow_occluded} is tagged with numpy dtype {@code ?}
	 * (boolean) so Python views it directly as {@code bool}.
	 */
	public static void writeFrame(ByteChannel out, FrameSink.CapturedFrame frame, boolean rgbAlpha, byte[] scratch) throws IOException {
		writeFrame(out, frame, rgbAlpha, scratch, new byte[Math.max(3, (scratch.length / 4) * 3)]);
	}

	public static void writeFrame(ByteChannel out, FrameSink.CapturedFrame frame, boolean rgbAlpha, byte[] scratch, byte[] rgbScratch) throws IOException {
		byte[] metaBytes = GSON.toJson(frame.meta()).getBytes(StandardCharsets.UTF_8);
		List<StreamSpec> specs = frame.specs();

		long payloadLen = 8L + 8L + 4L + metaBytes.length + 2L;
		byte[][] names = new byte[specs.size()][];
		byte[][] dtypes = new byte[specs.size()][];
		int[] channels = new int[specs.size()];
		int[] byteLens = new int[specs.size()];

		for (int i = 0; i < specs.size(); i++) {
			StreamSpec spec = specs.get(i);
			names[i] = spec.name().getBytes(StandardCharsets.UTF_8);
			boolean stripAlpha = !rgbAlpha && spec.name().equals("rgb") && spec.channels() == 4;
			int ch = stripAlpha ? 3 : spec.channels();
			String dtype = spec.name().equals("flow_occluded") ? "?" : spec.dtype().numpy;
			dtypes[i] = dtype.getBytes(StandardCharsets.US_ASCII);
			channels[i] = ch;
			int len = Math.toIntExact((long) spec.width() * spec.height() * ch * spec.dtype().bytes);
			byteLens[i] = len;
			payloadLen += 2L + names[i].length + 1L + dtypes[i].length + 4L + 4L + 2L + 4L + len;
		}
		if (payloadLen > Integer.MAX_VALUE) {
			throw new IOException("Frame payload exceeds 2 GiB: " + payloadLen);
		}

		ByteBuffer frameHeader = ByteBuffer.allocate(5 + 8 + 8 + 4).order(ByteOrder.BIG_ENDIAN);
		frameHeader.put(MSG_FRAME)
			.putInt((int) payloadLen)
			.putLong(frame.index())
			.putLong(frame.captureNanos())
			.putInt(metaBytes.length)
			.flip();
		writeFully(out, frameHeader);
		if (metaBytes.length > 0) {
			writeFully(out, ByteBuffer.wrap(metaBytes));
		}

		ByteBuffer countBuf = ByteBuffer.allocate(2).order(ByteOrder.BIG_ENDIAN);
		countBuf.putShort((short) specs.size()).flip();
		writeFully(out, countBuf);

		for (int i = 0; i < specs.size(); i++) {
			StreamSpec spec = specs.get(i);
			ByteBuffer sh = ByteBuffer.allocate(2 + names[i].length + 1 + dtypes[i].length + 4 + 4 + 2 + 4).order(ByteOrder.BIG_ENDIAN);
			sh.putShort((short) names[i].length)
				.put(names[i])
				.put((byte) dtypes[i].length)
				.put(dtypes[i])
				.putInt(spec.height())
				.putInt(spec.width())
				.putShort((short) channels[i])
				.putInt(byteLens[i])
				.flip();
			writeFully(out, sh);

			ByteBuffer data = frame.streams().get(spec.name());
			if (data == null) {
				throw new IOException("Missing buffer for stream " + spec.name());
			}
			ByteBuffer view = data.duplicate();
			view.rewind();
			boolean stripAlpha = !rgbAlpha && spec.name().equals("rgb") && spec.channels() == 4;
			if (stripAlpha) {
				writeRgbaAsRgb(out, view, spec.width() * spec.height(), scratch, rgbScratch);
			} else {
				view.limit(byteLens[i]);
				writeFully(out, view);
			}
		}
	}

	private static void writeRgbaAsRgb(ByteChannel out, ByteBuffer rgba, int pixels, byte[] scratch, byte[] rgbOut) throws IOException {
		int chunkPixels = Math.max(1, Math.min(scratch.length / 4, rgbOut.length / 3));
		int remaining = pixels;
		while (remaining > 0) {
			int batch = Math.min(remaining, chunkPixels);
			rgba.get(scratch, 0, batch * 4);
			for (int p = 0, src = 0, dst = 0; p < batch; p++, src += 4, dst += 3) {
				rgbOut[dst] = scratch[src];
				rgbOut[dst + 1] = scratch[src + 1];
				rgbOut[dst + 2] = scratch[src + 2];
			}
			writeFully(out, ByteBuffer.wrap(rgbOut, 0, batch * 3));
			remaining -= batch;
		}
	}

	public static void writeFully(ByteChannel out, ByteBuffer buffer) throws IOException {
		while (buffer.hasRemaining()) {
			int written = out.write(buffer);
			if (written < 0) {
				throw new EOFException("Stream closed while writing");
			}
		}
	}

	public static void readFully(ByteChannel in, ByteBuffer buffer) throws IOException {
		while (buffer.hasRemaining()) {
			int read = in.read(buffer);
			if (read < 0) {
				throw new EOFException("Stream closed while reading");
			}
		}
	}
}
