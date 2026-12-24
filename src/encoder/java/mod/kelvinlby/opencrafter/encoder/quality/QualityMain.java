package mod.kelvinlby.opencrafter.encoder.quality;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import mod.kelvinlby.opencrafter.encoder.config.QualityConfig;
import mod.kelvinlby.opencrafter.encoder.format.Recording;
import mod.kelvinlby.opencrafter.encoder.format.RecordingClip;
import mod.kelvinlby.opencrafter.encoder.quality.PacketScan.Result;
import mod.kelvinlby.opencrafter.encoder.quality.QualityFilter.Range;
import org.jspecify.annotations.Nullable;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import static mod.kelvinlby.opencrafter.encoder.quality.Activity.SECOND;
import static mod.kelvinlby.opencrafter.encoder.quality.QualityFilter.KEEP;

/** Produces a training allowlist and an independent audit trail, leaving the originals alone. */
public final class QualityMain {
	private static final Gson JSON = new GsonBuilder().disableHtmlEscaping().create();

	private record Options(Path input, Path output, Path cache, int workers, QualityConfig config) {
	}

	private record Decision(String file, long bytes, String connection, String id, @Nullable String player,
							long startMicros, long endMicros, String problem, List<Range> ranges) {
		static Decision from(Result r, QualityConfig config) {
			List<Range> ranges = r.problem() == null ? QualityFilter.classify(r.activity(), r.end(), config) : List.of();
			return new Decision(r.file(), r.bytes(), r.connection(), r.id(), r.player(), r.start(), r.end(), r.problem(), ranges);
		}

		Decision exclude(String reason) {
			return new Decision(file, bytes, connection, id, player, startMicros, endMicros, reason, List.of());
		}
	}

	private static final class Summary {
		long recordings, bytes, sessions, shortSessions, retainedSessions, retainedPlayers;
		long whole, mixed, excluded, clips, recordedMicros, keptMicros, wholeMicros;
		final Map<String, Long> rejectedRecordings = new TreeMap<>();
		final Map<String, Long> excludedMicros = new TreeMap<>();

		void reject(String reason, long duration) {
			excludedMicros.merge(reason, duration, Long::sum);
		}

		void add(Decision d, long kept) {
			recordings++;
			bytes += d.bytes;
			long duration = d.endMicros - d.startMicros;
			recordedMicros += duration;
			keptMicros += kept;
			if (d.problem != null) {
				reject(d.problem, duration);
				rejectedRecordings.merge(d.problem, 1L, Long::sum);
			} else {
				reject("loading", d.ranges.getFirst().startMicros() - d.startMicros);
				for (Range r : d.ranges) {
					if (r.reason().equals(KEEP)) clips++;
					else reject(r.reason(), r.duration());
				}
			}
			if (kept == 0) {
				excluded++;
			} else if (d.ranges.size() == 1) {
				whole++;
				wholeMicros += kept;
			} else {
				mixed++;
			}
		}
	}

	public static void main(String[] args) throws Exception {
		Options opts = parseArgs(args);
		run(opts.input(), opts.output(), opts.cache(), opts.workers(), opts.config());
	}

	public static void run(Path input, Path output, Path cache, int workers, QualityConfig config) throws Exception {
		config.validated();
		Path realInput = input.toRealPath();
		boolean singleRecording = !Files.isDirectory(realInput) || Recording.looksLikeRecording(realInput);
		Path root = singleRecording && realInput.getParent() != null ? realInput.getParent() : realInput;
		Path out = output.toAbsolutePath().normalize();
		Path cacheDir = cache.toAbsolutePath().normalize();
		if (out.startsWith(realInput) || cacheDir.startsWith(realInput) || Files.exists(out)) {
			throw new IOException("Use a new output folder and keep output and cache outside the recordings");
		}
		List<Path> files = PacketScan.files(realInput);
		if (files.isEmpty()) {
			throw new IOException("No finalized recordings in " + realInput);
		}
		List<Decision> rows = PacketScan.scanAll(root, cacheDir, files, Math.max(1, workers), config, r -> Decision.from(r, config));
		publish(root, out, rows, config);
	}

	private static Options parseArgs(String[] args) throws IOException {
		if (args.length == 0) {
			throw new IllegalArgumentException(
				"Usage: QualityMain <input> <output> <cache> <workers> OR --input <dir> --output <dir> [--cache <dir>] [--workers N] [--config <quality.json>]");
		}
		boolean flagMode = false;
		for (String arg : args) {
			if (arg.startsWith("--")) {
				flagMode = true;
				break;
			}
		}
		if (!flagMode) {
			if (args.length < 4) {
				throw new IllegalArgumentException("Expected 4 positional arguments: <input> <output> <cache> <workers>");
			}
			return new Options(Path.of(args[0]), Path.of(args[1]), Path.of(args[2]), Integer.parseInt(args[3]), new QualityConfig());
		}
		Path input = null;
		Path output = null;
		Path cache = null;
		int workers = 2;
		QualityConfig config = new QualityConfig();
		for (int i = 0; i < args.length; i++) {
			String arg = args[i];
			String key = arg.contains("=") ? arg.substring(0, arg.indexOf('=')) : arg;
			String value = arg.contains("=") ? arg.substring(arg.indexOf('=') + 1) : null;
			if (value == null) {
				if (i + 1 >= args.length) {
					throw new IllegalArgumentException("Missing value for " + key);
				}
				value = args[++i];
			}
			switch (key) {
				case "--input" -> input = Path.of(value);
				case "--output" -> output = Path.of(value);
				case "--cache" -> cache = Path.of(value);
				case "--workers" -> workers = Integer.parseInt(value);
				case "--config" -> config = QualityConfig.load(Path.of(value));
				default -> throw new IllegalArgumentException("Unknown option " + key);
			}
		}
		if (input == null || output == null) {
			throw new IllegalArgumentException("Need --input and --output");
		}
		if (cache == null) {
			cache = Path.of(output.toAbsolutePath().normalize() + ".cache");
		}
		return new Options(input, output, cache, Math.max(1, workers), config.validated());
	}

	private static void publish(Path root, Path output, List<Decision> rows, QualityConfig config) throws IOException {
		long minSessionMicros = config.minSessionSeconds * SECOND;
		// The clock starts at connection time, even across a dimension change or copied bootstrap.
		Map<String, Long> ends = new HashMap<>();
		for (Decision row : rows) {
			if (row.connection != null) ends.merge(row.connection, row.endMicros, Math::max);
		}
		Summary summary = new Summary();
		summary.sessions = ends.size();
		summary.shortSessions = ends.values().stream().filter(end -> end < minSessionMicros).count();
		Set<String> seen = new HashSet<>(), sessions = new HashSet<>(), players = new HashSet<>();
		Files.createDirectories(output.getParent());
		Path staging = Files.createTempDirectory(output.getParent(), ".quality-");
		Path whole = Files.createDirectory(staging.resolve("whole"));
		try (var audit = Files.newBufferedWriter(staging.resolve("audit.jsonl"));
			 var clips = Files.newBufferedWriter(staging.resolve("clips.jsonl"))) {
			for (Decision row : rows) {
				if (row.connection != null && ends.get(row.connection) < minSessionMicros) {
					row = row.exclude("short_session");
				} else if (row.id != null && !seen.add(row.id)) {
					row = row.exclude("duplicate");
				}
				long kept = writeClips(root, clips, row);
				if (kept > 0) {
					sessions.add(row.connection);
					players.add(playerKey(row));
					if (row.ranges.size() == 1) linkRecording(root.resolve(row.file), whole.resolve(row.file));
				}
				audit.write(JSON.toJson(row));
				audit.newLine();
				summary.add(row, kept);
			}
		}
		summary.retainedSessions = sessions.size();
		summary.retainedPlayers = players.size();
		String report = new GsonBuilder().setPrettyPrinting().create().toJson(summary);
		Files.writeString(staging.resolve("summary.json"), report + "\n");
		Files.move(staging, output);
		System.out.println(report);
	}

	private static String playerKey(Decision row) {
		if (row.player != null && !row.player.isBlank()) {
			return row.player;
		}
		Path rel = Path.of(row.file);
		if (rel.getNameCount() > 1) {
			return rel.getName(0).toString();
		}
		return row.connection != null ? row.connection : row.file;
	}

	private static long writeClips(Path root, BufferedWriter out, Decision row) throws IOException {
		long kept = 0;
		for (Range r : row.ranges) {
			if (r.reason().equals(KEEP)) {
				out.write(JSON.toJson(new RecordingClip(root.resolve(row.file).toString(), row.connection, r.startMicros(), r.endMicros())));
				out.newLine();
				kept += r.duration();
			}
		}
		return kept;
	}

	private static void linkRecording(Path source, Path target) throws IOException {
		Files.createDirectories(target.getParent());
		if (Files.isDirectory(source) || source.getFileName().toString().endsWith(".tar")) {
			Files.createSymbolicLink(target, source);
			return;
		}
		for (var part : Recording.open(source).segments()) {
			Files.createSymbolicLink(target.resolveSibling(part.name()), source.resolveSibling(part.name()));
		}
	}
}
