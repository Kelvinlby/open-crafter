package mod.kelvinlby.opencrafter.encoder.quality;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import mod.kelvinlby.opencrafter.encoder.config.QualityConfig;
import mod.kelvinlby.opencrafter.encoder.config.ViaConfig;
import mod.kelvinlby.opencrafter.encoder.format.AtomicFiles;
import mod.kelvinlby.opencrafter.encoder.format.EncoderVersion;
import mod.kelvinlby.opencrafter.encoder.format.McrecHeader;
import mod.kelvinlby.opencrafter.encoder.format.Rec;
import mod.kelvinlby.opencrafter.encoder.format.Recording;
import mod.kelvinlby.opencrafter.encoder.format.RecordingReader;
import mod.kelvinlby.opencrafter.encoder.format.SegmentReader;
import mod.kelvinlby.opencrafter.encoder.translate.ProtocolNormalizer;
import mod.kelvinlby.opencrafter.encoder.translate.RecordingTranslator;
import mod.kelvinlby.opencrafter.encoder.translate.TranslationException;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Reads finalized recordings once and caches raw {@link Activity} telemetry privately outside the
 * source tree, so threshold tweaks in {@link QualityConfig} reuse cached scans without re-reading.
 */
final class PacketScan {
	private static final Gson JSON = new Gson();

	record Result(String file, long bytes, String connection, String id, @Nullable String player,
				  long start, long end, String problem, Activity activity) {
		Result(String file, long bytes, String connection, String id, long start, long end,
			   String problem, Activity activity) {
			this(file, bytes, connection, id, null, start, end, problem, activity);
		}
	}

	static Result read(Path root, Path file) throws IOException {
		return read(root, file, null, true, new ViaConfig(), null);
	}

	static Result read(Path root, Path file, @Nullable GameplayEvents events) throws IOException {
		return read(root, file, events, true, new ViaConfig(), null);
	}

	static Result read(Path root, Path file, @Nullable GameplayEvents events, boolean strictMetadata,
					   ViaConfig via, @Nullable Path viaCacheRoot) throws IOException {
		Recording original = Recording.open(file);
		for (var part : original.segments()) {
			if (part.name().endsWith(".part")) {
				throw new IOException("unfinished_segment");
			}
		}
		String relPath = relativePath(root, file);
		long storedBytes = original.storedBytes();
		int nativeProtocol = EncoderVersion.protocolVersion();

		Recording active = original;
		boolean translated = false;
		McrecHeader firstPeek;
		try (RecordingReader peek = original.reader()) {
			firstPeek = peek.header();
		}
		if (ProtocolNormalizer.needsTranslation(firstPeek, nativeProtocol)) {
			if (!via.enabled) {
				throw new IOException("unsupported_protocol");
			}
			Path cacheDir = RecordingTranslator.resolveCacheDir(via,
				viaCacheRoot != null ? viaCacheRoot : Path.of(System.getProperty("java.io.tmpdir"), "open-crafter-via-cache"));
			Path target = RecordingTranslator.cacheTarget(cacheDir, file);
			Path viaWork = cacheDir.resolve(".via");
			try {
				RecordingTranslator.Translated res = RecordingTranslator.ensureNative(original, firstPeek, target, viaWork, via);
				active = Recording.open(res.playable());
				translated = res.translated();
			} catch (TranslationException e) {
				throw new IOException("unsupported_protocol: " + e.getMessage(), e);
			}
		}

		boolean isArchiveOrDir = Files.isDirectory(file) || file.getFileName().toString().endsWith(".tar");
		Activity activity = new Activity();
		McrecHeader first = null;
		String id = null, connection = null, player = null;
		long end = 0;
		List<Recording.SegmentSource> parts = active.segments();
		for (int i = 0; i < parts.size(); i++) {
			var part = parts.get(i);
			if (part.name().endsWith(".part")) {
				throw new IOException("unfinished_segment");
			}
			try (var reader = SegmentReader.open(part.name(), part.opener().open())) {
				McrecHeader h = reader.header();
				JsonObject json = h.json();
				if (h.protocolVersion() != nativeProtocol) {
					throw new IOException("unsupported_protocol");
				}
				if (i == 0) {
					first = h;
					id = resolveRecordingId(json, relPath, strictMetadata);
					connection = resolveConnectionId(json, relPath, strictMetadata);
					player = resolvePlayerKey(h);
					if (!resolveBootstrapComplete(json, strictMetadata)) {
						throw new IOException("bad_bootstrap");
					}
				}
				validateSegmentMetadata(json, i, id, connection, strictMetadata);
				Rec packet;
				while ((packet = reader.next()) != null) {
					if (packet.timeMicros() < end) {
						throw new IOException("clock_reset");
					}
					end = packet.timeMicros();
					activity.accept(packet);
					if (events != null) {
						events.accept(packet);
					}
				}
				if (reader.truncation() != null) {
					throw new IOException(reader.truncation());
				}
				String next = i + 1 < parts.size() ? parts.get(i + 1).name() : null;
				if (!translated && !isArchiveOrDir) {
					if (!Objects.equals(next, reader.nextSegment())) {
						throw new IOException("broken_chain");
					}
				} else if (reader.nextSegment() != null && next != null && !next.equals(reader.nextSegment())) {
					throw new IOException("broken_chain");
				}
				end = reader.lastMicros();
			}
		}
		if (first == null) {
			throw new IOException("empty_recording");
		}
		long start = first.segmentStartMicros();
		if (end < start || (activity.loaded >= 0 && activity.loaded < start)) {
			throw new IOException("invalid_clock");
		}
		return new Result(relPath, storedBytes, connection, id, player, start, end, activity.problem(), activity);
	}

	private static String resolveRecordingId(JsonObject json, String relPath, boolean strict) throws IOException {
		String val = nonBlankString(json, "recordingId");
		if (val != null) {
			return val;
		}
		if (strict) {
			throw new IOException("missing_recording_id");
		}
		return relPath;
	}

	private static String resolveConnectionId(JsonObject json, String relPath, boolean strict) throws IOException {
		String val = nonBlankString(json, "connectionId");
		if (val != null) {
			return val;
		}
		if (strict) {
			throw new IOException("missing_connection_id");
		}
		String session = nonBlankString(json, "sessionId");
		return session != null ? session : "file:" + relPath;
	}

	private static boolean resolveBootstrapComplete(JsonObject json, boolean strict) throws IOException {
		JsonElement el = json.get("bootstrapComplete");
		if (el == null || el.isJsonNull()) {
			if (strict) {
				throw new IOException("missing_bootstrap_complete");
			}
			return true;
		}
		return el.getAsBoolean();
	}

	private static void validateSegmentMetadata(JsonObject json, int index, String id, String connection, boolean strict) throws IOException {
		JsonElement segIdx = json.get("segmentIndex");
		if (segIdx == null || segIdx.isJsonNull()) {
			if (strict) {
				throw new IOException("wrong_segment");
			}
		} else if (segIdx.getAsInt() != index) {
			throw new IOException("wrong_segment");
		}
		String recId = nonBlankString(json, "recordingId");
		if (recId != null) {
			if (!id.equals(recId)) {
				throw new IOException("wrong_segment");
			}
		} else if (strict) {
			throw new IOException("wrong_segment");
		}
		String connId = nonBlankString(json, "connectionId");
		if (connId != null) {
			if (!connection.equals(connId)) {
				throw new IOException("wrong_segment");
			}
		} else if (strict) {
			throw new IOException("wrong_segment");
		}
	}

	private static @Nullable String resolvePlayerKey(McrecHeader header) {
		String uuid = header.playerUuid();
		if (uuid != null && !uuid.isBlank()) {
			return uuid;
		}
		String name = header.playerName();
		if (name != null && !name.isBlank() && !name.equals("unknown")) {
			return name;
		}
		return null;
	}

	private static @Nullable String nonBlankString(JsonObject json, String key) {
		JsonElement el = json.get(key);
		if (el == null || el.isJsonNull()) {
			return null;
		}
		String value = el.getAsString();
		return value.isBlank() ? null : value;
	}

	private static String relativePath(@Nullable Path root, Path file) {
		if (root == null || file.equals(root)) {
			return file.getFileName().toString();
		}
		String rel = root.relativize(file).toString();
		return rel.isEmpty() ? file.getFileName().toString() : rel;
	}

	private static Path cacheFile(@Nullable Path root, Path cache, Path file) {
		return cache.resolve(relativePath(root, file) + ".json.gz");
	}

	private static Result load(Path path) throws IOException {
		try (var in = new InputStreamReader(new GZIPInputStream(Files.newInputStream(path)))) {
			return JSON.fromJson(in, Result.class);
		}
	}

	private static boolean unchanged(Recording source, long bytes, Path target) throws IOException {
		var cached = Files.getLastModifiedTime(target);
		for (var part : source.segments()) {
			if (part.name().endsWith(".part")) {
				return false;
			}
		}
		if (source.latestModifiedTime().compareTo(cached) > 0) {
			return false;
		}
		return source.storedBytes() == bytes;
	}

	private static Result scan(Path root, Path file, Path cache, QualityConfig config) throws IOException {
		Path target = cacheFile(root, cache, file);
		String relPath = relativePath(root, file);
		if (Files.exists(target)) {
			Result saved = load(target);
			Recording source = Recording.open(file);
			if (saved.id != null && saved.file.equals(relPath)
				&& unchanged(source, saved.bytes, target)) {
				return saved;
			}
		}
		Result result;
		try {
			result = read(root, file, null, config.strictMetadata, config.via, cache.resolve("via-translated"));
		} catch (IOException | RuntimeException e) {
			long bytes;
			try {
				bytes = Recording.open(file).storedBytes();
			} catch (IOException ignored) {
				bytes = Files.isRegularFile(file) ? Files.size(file) : 0L;
			}
			result = new Result(relPath, bytes, null, null, null, 0, 0,
				"invalid: " + e, null);
		}
		if (result.id == null) {
			return result;
		}
		Files.createDirectories(target.getParent());
		Path tmp = Files.createTempFile(target.getParent(), "scan", ".tmp");
		try {
			try (var out = new OutputStreamWriter(new GZIPOutputStream(Files.newOutputStream(tmp)))) {
				JSON.toJson(result, out);
			}
			AtomicFiles.moveReplacing(tmp, target);
		} finally {
			Files.deleteIfExists(tmp);
		}
		return result;
	}

	/** Finds every finalized recording (.mcrec, .tar, or session directory) under {@code root}. */
	static List<Path> files(Path root) throws IOException {
		List<Path> found = new ArrayList<>();
		if (!Files.isDirectory(root) || Recording.looksLikeRecording(root)) {
			if (Recording.looksLikeRecording(root) && !root.getFileName().toString().endsWith(".part")) {
				found.add(root);
			}
			return found;
		}
		Files.walkFileTree(root, new SimpleFileVisitor<>() {
			@Override
			public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
				if (!dir.equals(root) && Recording.looksLikeRecording(dir)) {
					if (!dir.getFileName().toString().endsWith(".part")) {
						found.add(dir);
					}
					return FileVisitResult.SKIP_SUBTREE;
				}
				return FileVisitResult.CONTINUE;
			}

			@Override
			public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
				String name = file.getFileName().toString();
				if (!name.endsWith(".part") && Recording.looksLikeRecording(file)) {
					found.add(file);
				}
				return FileVisitResult.CONTINUE;
			}
		});
		return found.stream().distinct().sorted().toList();
	}

	static <T> List<T> scanAll(Path root, Path cache, List<Path> files, int workers, Function<Result, T> reduce) throws Exception {
		return scanAll(root, cache, files, workers, new QualityConfig(), reduce);
	}

	static <T> List<T> scanAll(Path root, Path cache, List<Path> files, int workers, QualityConfig config,
							   Function<Result, T> reduce) throws Exception {
		Files.createDirectories(cache);
		Path identity = cache.resolve("source.txt");
		if (!Files.exists(identity)) {
			Files.writeString(identity, root.toString(), java.nio.file.StandardOpenOption.CREATE_NEW);
		}
		if (!Files.readString(identity).equals(root.toString())) {
			throw new IOException("Cache belongs to another archive");
		}
		AtomicLong bytes = new AtomicLong();
		AtomicInteger done = new AtomicInteger();
		try (var pool = Executors.newFixedThreadPool(workers)) {
			var jobs = files.stream().map(file -> pool.submit(() -> {
				Result result = scan(root, file, cache, config);
				long total = bytes.addAndGet(result.bytes);
				int n = done.incrementAndGet();
				if (n % 250 == 0 || n == files.size()) {
					System.out.printf("%d/%d %.3f GB%n", n, files.size(), total / 1e9);
				}
				return reduce.apply(result);
			})).toList();
			List<T> rows = new ArrayList<>(files.size());
			for (var job : jobs) {
				rows.add(job.get());
			}
			return rows;
		}
	}
}
