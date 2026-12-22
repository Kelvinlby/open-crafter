package mod.kelvinlby.opencrafter.encoder.quality;

import com.google.gson.Gson;
import mod.kelvinlby.opencrafter.encoder.format.McrecHeader;
import mod.kelvinlby.opencrafter.encoder.format.Rec;
import mod.kelvinlby.opencrafter.encoder.format.Recording;
import mod.kelvinlby.opencrafter.encoder.format.SegmentReader;

import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/** Read immutable, finalized AnarchyMC recordings once. Cache privately, outside the source tree. */
final class PacketScan {
	private static final Gson JSON = new Gson();

	record Result(String file, long bytes, String connection, String id, long start, long end,
				  String problem, Activity activity) {}

	static Result read(Path root, Path file) throws IOException {
		return read(root, file, null);
	}

	static Result read(Path root, Path file, GameplayEvents events) throws IOException {
		Recording recording = Recording.open(file);
		Activity activity = new Activity();
		McrecHeader first = null;
		String id = null, connection = null;
		long end = 0;
		List<Recording.SegmentSource> parts = recording.segments();
		for (int i = 0; i < parts.size(); i++) {
			var part = parts.get(i);
			if (part.name().endsWith(".part")) throw new IOException("unfinished_segment");
			try (var reader = SegmentReader.open(part.name(), part.opener().open())) {
				var h = reader.header();
				var json = h.json();
				if (h.protocolVersion() != 777) throw new IOException("unsupported_protocol");
				if (i == 0) {
					first = h;
					id = json.get("recordingId").getAsString();
					connection = json.get("connectionId").getAsString();
					if (!json.get("bootstrapComplete").getAsBoolean()) throw new IOException("bad_bootstrap");
				}
				if (json.get("segmentIndex").getAsInt() != i || !id.equals(json.get("recordingId").getAsString())
					|| !connection.equals(json.get("connectionId").getAsString())) throw new IOException("wrong_segment");
				Rec packet;
				while ((packet = reader.next()) != null) {
					if (packet.timeMicros() < end) throw new IOException("clock_reset");
					end = packet.timeMicros();
					activity.accept(packet);
					if (events != null) events.accept(packet);
				}
				if (reader.truncation() != null) throw new IOException(reader.truncation());
				String next = i + 1 < parts.size() ? parts.get(i + 1).name() : null;
				if (!Objects.equals(next, reader.nextSegment())) throw new IOException("broken_chain");
				end = reader.lastMicros();
			}
		}
		long start = first.segmentStartMicros();
		if (end < start || (activity.loaded >= 0 && activity.loaded < start)) throw new IOException("invalid_clock");
		return new Result(root.relativize(file).toString(), recording.storedBytes(), connection, id,
			start, end, activity.problem(), activity);
	}

	private static Path cacheFile(Path root, Path cache, Path file) {
		return cache.resolve(root.relativize(file) + ".json.gz");
	}

	private static Result load(Path path) throws IOException {
		try (var in = new InputStreamReader(new GZIPInputStream(Files.newInputStream(path)))) {
			return JSON.fromJson(in, Result.class);
		}
	}

	private static boolean unchanged(Recording source, long bytes, Path target) throws IOException {
		var cached = Files.getLastModifiedTime(target);
		for (var part : source.segments()) {
			if (part.name().endsWith(".part")) return false;
			if (Files.getLastModifiedTime(source.path().resolveSibling(part.name())).compareTo(cached) > 0) return false;
		}
		return source.storedBytes() == bytes;
	}

	private static Result scan(Path root, Path file, Path cache) throws IOException {
		Path target = cacheFile(root, cache, file);
		if (Files.exists(target)) {
			Result saved = load(target);
			Recording source = Recording.open(file);
			if (saved.id != null && saved.file.equals(root.relativize(file).toString())
				&& unchanged(source, saved.bytes, target)) {
				return saved;
			}
		}
		Result result;
		try {
			result = read(root, file);
		} catch (IOException | RuntimeException e) {
			result = new Result(root.relativize(file).toString(), Recording.open(file).storedBytes(), null, null, 0, 0,
				"invalid: " + e, null);
		}
		if (result.id == null) return result;
		Files.createDirectories(target.getParent());
		Path tmp = Files.createTempFile(target.getParent(), "scan", ".tmp");
		try (var out = new OutputStreamWriter(new GZIPOutputStream(Files.newOutputStream(tmp)))) {
			JSON.toJson(result, out);
		}
		Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE);
		return result;
	}

	static List<Path> files(Path root) throws IOException {
		try (var paths = Files.walk(root)) {
			return paths.filter(p -> p.toString().endsWith(".mcrec") && Files.isRegularFile(p))
				.filter(Recording::looksLikeRecording).sorted().toList();
		}
	}

	static <T> List<T> scanAll(Path root, Path cache, List<Path> files, int workers, Function<Result, T> reduce) throws Exception {
		Files.createDirectories(cache);
		Path identity = cache.resolve("source.txt");
		if (!Files.exists(identity)) {
			Files.writeString(identity, root.toString(), java.nio.file.StandardOpenOption.CREATE_NEW);
		}
		if (!Files.readString(identity).equals(root.toString())) throw new IOException("Cache belongs to another archive");
		AtomicLong bytes = new AtomicLong();
		AtomicInteger done = new AtomicInteger();
		try (var pool = Executors.newFixedThreadPool(workers)) {
			var jobs = files.stream().map(file -> pool.submit(() -> {
				Result result = scan(root, file, cache);
				long total = bytes.addAndGet(result.bytes);
				int n = done.incrementAndGet();
				if (n % 250 == 0 || n == files.size()) System.out.printf("%d/%d %.3f GB%n", n, files.size(), total / 1e9);
				return reduce.apply(result);
			})).toList();
			List<T> rows = new ArrayList<>(files.size());
			for (var job : jobs) rows.add(job.get());
			return rows;
		}
	}
}
