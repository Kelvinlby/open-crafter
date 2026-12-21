package mod.kelvinlby.opencrafter.encoder.quality;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import mod.kelvinlby.opencrafter.encoder.format.Recording;
import mod.kelvinlby.opencrafter.encoder.format.RecordingClip;
import mod.kelvinlby.opencrafter.encoder.quality.PacketScan.Result;
import mod.kelvinlby.opencrafter.encoder.quality.QualityFilter.Range;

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
	private static final long MIN_SESSION = 120 * SECOND;

	private record Decision(String file, long bytes, String connection, String id, long startMicros,
							long endMicros, String problem, List<Range> ranges) {
		static Decision from(Result r) {
			List<Range> ranges = r.problem() == null ? QualityFilter.classify(r.activity(), r.end()) : List.of();
			return new Decision(r.file(), r.bytes(), r.connection(), r.id(), r.start(), r.end(), r.problem(), ranges);
		}

		Decision exclude(String reason) {
			return new Decision(file, bytes, connection, id, startMicros, endMicros, reason, List.of());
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
		Path root = Path.of(args[0]).toRealPath();
		Path output = Path.of(args[1]).toAbsolutePath().normalize();
		Path cache = Path.of(args[2]).toAbsolutePath().normalize();
		if (output.startsWith(root) || cache.startsWith(root) || Files.exists(output)) {
			throw new IOException("Use a new output folder and keep output and cache outside the recordings");
		}
		List<Path> files = PacketScan.files(root);
		if (files.isEmpty()) throw new IOException("No finalized recordings in " + root);
		List<Decision> rows = PacketScan.scanAll(root, cache, files, Integer.parseInt(args[3]), Decision::from);
		publish(root, output, rows);
	}

	private static void publish(Path root, Path output, List<Decision> rows) throws IOException {
		// The clock starts at connection time, even across a dimension change or copied bootstrap.
		Map<String, Long> ends = new HashMap<>();
		for (Decision row : rows) {
			if (row.connection != null) ends.merge(row.connection, row.endMicros, Math::max);
		}
		Summary summary = new Summary();
		summary.sessions = ends.size();
		summary.shortSessions = ends.values().stream().filter(end -> end < MIN_SESSION).count();
		Set<String> seen = new HashSet<>(), sessions = new HashSet<>(), players = new HashSet<>();
		Files.createDirectories(output.getParent());
		Path staging = Files.createTempDirectory(output.getParent(), ".quality-");
		Path whole = Files.createDirectory(staging.resolve("whole"));
		try (var audit = Files.newBufferedWriter(staging.resolve("audit.jsonl"));
			 var clips = Files.newBufferedWriter(staging.resolve("clips.jsonl"))) {
			for (Decision row : rows) {
				if (row.connection != null && ends.get(row.connection) < MIN_SESSION) {
					row = row.exclude("short_session");
				} else if (row.id != null && !seen.add(row.id)) {
					row = row.exclude("duplicate");
				}
				long kept = writeClips(root, clips, row);
				if (kept > 0) {
					sessions.add(row.connection);
					players.add(Path.of(row.file).getName(0).toString());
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
		for (var part : Recording.open(source).segments()) {
			Files.createSymbolicLink(target.resolveSibling(part.name()), source.resolveSibling(part.name()));
		}
	}
}
