package mod.kelvinlby.opencrafter.encoder.output;

import mod.kelvinlby.opencrafter.encoder.pipeline.EncodeConfig;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Writes one episode's frames on its own thread, so encoding overlaps rendering. The render thread
 * hands over frames through a short queue and waits only when the writer falls behind. Array
 * streams (flow, depth) are packed and compressed on a small pool, several frames at once, and
 * written in frame order: one thread alone cannot keep up with the renderer.
 *
 * <p>Files: {@code rgb.mkv} (or as configured), one {@code <stream>.ocs} per array stream
 * ({@code optical_flow}, {@code scene_flow}, {@code depth}, {@code flow_occluded}),
 * {@code frames.jsonl.zst} (one line of metadata per frame, in frame order).
 */
public final class EpisodeWriter implements FrameSink {
	private static final int QUEUE_FRAMES = 6;
	private static final int ENCODE_THREADS = Math.clamp(Runtime.getRuntime().availableProcessors() / 4, 1, 4);
	private static final int IN_FLIGHT_FRAMES = ENCODE_THREADS * 2;
	private static final Frame END = new Frame(-1, Map.of(), Map.of());

	private final Path dir;
	private final EncodeConfig config;
	private final BlockingQueue<Frame> queue = new ArrayBlockingQueue<>(QUEUE_FRAMES);
	private final Map<String, ArrayDeque<ByteBuffer>> pool = new ConcurrentHashMap<>();
	private final Map<String, AutoCloseable> writers = new LinkedHashMap<>();
	private final ExecutorService encoders = Executors.newFixedThreadPool(ENCODE_THREADS,
		Thread.ofPlatform().name("open-crafter-encoder-pack-", 0).daemon().factory());
	private final ArrayDeque<Pending> inFlight = new ArrayDeque<>();
	private final JsonlWriter frames;
	private final Thread thread;
	private volatile @Nullable Throwable failure;
	private long written;

	/** One captured frame: its streams (owned by the writer until written) and metadata. */
	public record Frame(long index, Map<String, ByteBuffer> streams, Map<String, Object> meta) {
	}

	/** A frame whose array streams are being encoded on the pool. */
	private record Pending(Frame frame, Map<String, Future<ArrayStreamWriter.Encoded>> encoded) {
	}

	public EpisodeWriter(Path dir, EncodeConfig config) throws IOException {
		this.dir = dir;
		this.config = config;
		Files.createDirectories(dir);
		this.frames = new JsonlWriter(dir.resolve("frames.jsonl.zst"), 6);
		this.thread = Thread.ofPlatform().name("open-crafter-encoder-writer").daemon().start(this::run);
	}

	/** A buffer for one frame of a stream, reused once written. */
	@Override
	public ByteBuffer borrow(String stream, int bytes) {
		ArrayDeque<ByteBuffer> free = pool.computeIfAbsent(stream, s -> new ArrayDeque<>());
		ByteBuffer buffer;
		synchronized (free) {
			buffer = free.poll();
		}
		if (buffer == null || buffer.capacity() != bytes) {
			buffer = ByteBuffer.allocateDirect(bytes).order(ByteOrder.LITTLE_ENDIAN);
		}
		return buffer.clear();
	}

	@Override
	public void submit(CapturedFrame frame) {
		submit(new Frame(frame.index(), frame.streams(), frame.meta()));
	}

	/** Queues a frame; blocks while the writer is behind. */
	public void submit(Frame frame) {
		rethrowFailure();
		try {
			queue.put(frame);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IllegalStateException("Interrupted while queueing a frame", e);
		}
	}

	@Override
	public long written() {
		return written;
	}

	@Override
	public void close() throws IOException {
		try {
			queue.put(END);
			thread.join();
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IOException("Interrupted while finishing the episode", e);
		}
		IOException closing = closeWriters();
		rethrowFailure();
		if (closing != null) {
			throw closing;
		}
	}

	/** Bytes per stream on disk, for the episode summary. */
	public Map<String, Long> storedBytes() {
		Map<String, Long> sizes = new LinkedHashMap<>();
		try (var files = Files.list(dir)) {
			files.filter(Files::isRegularFile).forEach(f -> sizes.put(f.getFileName().toString(), f.toFile().length()));
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
		return sizes;
	}

	private void run() {
		try {
			pump();
		} catch (Throwable t) {
			failure = t;
			queue.clear();
		} finally {
			encoders.shutdownNow();
		}
	}

	/** Starts frames as they arrive (up to {@link #IN_FLIGHT_FRAMES}) and writes the oldest when nothing new is waiting. */
	private void pump() throws Exception {
		while (true) {
			Frame next = inFlight.isEmpty() ? queue.take() : queue.poll();
			if (next == END) {
				while (!inFlight.isEmpty()) {
					finish(inFlight.poll());
				}
				return;
			}
			if (next == null || inFlight.size() >= IN_FLIGHT_FRAMES) {
				finish(inFlight.poll());
			}
			if (next != null) {
				inFlight.add(start(next));
			}
		}
	}

	private Pending start(Frame frame) throws IOException {
		Map<String, Future<ArrayStreamWriter.Encoded>> encoded = new LinkedHashMap<>();
		for (Map.Entry<String, ByteBuffer> stream : frame.streams().entrySet()) {
			if (writer(stream.getKey()) instanceof ArrayStreamWriter array) {
				ByteBuffer data = stream.getValue().rewind();
				encoded.put(stream.getKey(), encoders.submit(() -> array.encode(data)));
			}
		}
		return new Pending(frame, encoded);
	}

	private void finish(Pending pending) throws Exception {
		for (Map.Entry<String, ByteBuffer> stream : pending.frame().streams().entrySet()) {
			writeStream(stream.getKey(), stream.getValue(), pending.encoded().get(stream.getKey()));
			giveBack(stream.getKey(), stream.getValue());
		}
		frames.write(pending.frame().meta());
		written++;
	}

	private void writeStream(String name, ByteBuffer data, @Nullable Future<ArrayStreamWriter.Encoded> encoded) throws Exception {
		switch (writer(name)) {
			case RgbVideoWriter rgb -> rgb.write(data.rewind());
			case ArrayStreamWriter array -> array.append(awaitEncoded(encoded));
			default -> throw new IllegalStateException("No writer for " + name);
		}
	}

	private static ArrayStreamWriter.Encoded awaitEncoded(@Nullable Future<ArrayStreamWriter.Encoded> encoded) throws Exception {
		if (encoded == null) {
			throw new IllegalStateException("Array stream frame was never encoded");
		}
		try {
			return encoded.get();
		} catch (ExecutionException e) {
			throw e.getCause() instanceof Exception cause ? cause : e;
		}
	}

	private AutoCloseable writer(String name) throws IOException {
		AutoCloseable writer = writers.get(name);
		if (writer == null) {
			writer = openWriter(name);
			writers.put(name, writer);
		}
		return writer;
	}

	private AutoCloseable openWriter(String stream) throws IOException {
		return switch (stream) {
			case "rgb" -> new RgbVideoWriter(dir, config);
			case "optical_flow" -> arrayWriter(stream, vectorCodec(config.opticalFlow, 2), config.opticalFlow.zstdLevel);
			case "scene_flow" -> arrayWriter(stream, vectorCodec(config.sceneFlow, 3), config.sceneFlow.zstdLevel);
			case "depth" -> arrayWriter(stream, ArrayCodec.forDepth(config.depth.precision), config.depth.zstdLevel);
			case "flow_occluded" -> arrayWriter(stream, new ArrayCodec.Bits(), config.opticalFlow.zstdLevel);
			default -> throw new IOException("Unknown vision stream " + stream);
		};
	}

	/** {@code <stream>.ocs} in the episode folder. */
	private ArrayStreamWriter arrayWriter(String stream, ArrayCodec codec, int zstdLevel) throws IOException {
		return new ArrayStreamWriter(dir.resolve(stream + ".ocs"), stream, config.width, config.height, codec, zstdLevel);
	}

	private static ArrayCodec vectorCodec(EncodeConfig.FloatStream settings, int channels) {
		return ArrayCodec.forVectors(settings.precision, channels, settings.q16Scale);
	}

	private void giveBack(String stream, ByteBuffer buffer) {
		ArrayDeque<ByteBuffer> free = pool.computeIfAbsent(stream, s -> new ArrayDeque<>());
		synchronized (free) {
			if (free.size() < QUEUE_FRAMES + IN_FLIGHT_FRAMES + 2) {
				free.push(buffer);
			}
		}
	}

	private @Nullable IOException closeWriters() {
		IOException first = null;
		for (AutoCloseable writer : writers.values()) {
			first = closeQuietly(writer, first);
		}
		return closeQuietly(frames, first);
	}

	private static @Nullable IOException closeQuietly(AutoCloseable closeable, @Nullable IOException first) {
		try {
			closeable.close();
			return first;
		} catch (Exception e) {
			IOException error = e instanceof IOException io ? io : new IOException(e);
			if (first != null) {
				first.addSuppressed(error);
				return first;
			}
			return error;
		}
	}

	private void rethrowFailure() {
		Throwable t = failure;
		if (t != null) {
			throw new IllegalStateException("Episode writer failed", t);
		}
	}
}
