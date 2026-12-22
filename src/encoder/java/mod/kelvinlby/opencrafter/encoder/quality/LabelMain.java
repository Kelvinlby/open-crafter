package mod.kelvinlby.opencrafter.encoder.quality;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import mod.kelvinlby.opencrafter.encoder.format.RecordingClip;
import mod.kelvinlby.opencrafter.encoder.quality.GameplayLabels.Evidence;
import mod.kelvinlby.opencrafter.encoder.quality.GameplayLabels.Label;
import mod.kelvinlby.opencrafter.encoder.quality.GameplayLabels.Row;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Map;
import java.util.zip.GZIPOutputStream;

import static java.nio.charset.StandardCharsets.UTF_8;

/** Annotate a filter snapshot in manifest order, reading each recording only once. */
public final class LabelMain {
	private static final Gson JSON = new Gson();

	record Source(PacketScan.Result scan, GameplayEvents events) {}

	@FunctionalInterface
	interface Reader {
		Source read(Path source) throws IOException;
	}

	private static final class Summary {
		String manifestSha256;
		long recordings, clips, keptMicros, supportedMicros, mixedClips, unsupportedClips;
		final Map<Label, Long> micros = new EnumMap<>(Label.class);
		final Map<Label, Long> dominantClips = new EnumMap<>(Label.class);
		final Map<Label, Long> supportedByLabel = new EnumMap<>(Label.class);
		final Map<Evidence, Long> byEvidenceMicros = new EnumMap<>(Evidence.class);

		void add(Row row) {
			clips++;
			dominantClips.merge(row.dominant(), 1L, Long::sum);
			if (row.supportedMicros() == 0) unsupportedClips++;
			if (row.spans().stream().anyMatch(s -> s.label() != row.dominant())) mixedClips++;
			supportedMicros += row.supportedMicros();
			for (var span : row.spans()) {
				keptMicros += span.duration();
				micros.merge(span.label(), span.duration(), Long::sum);
				byEvidenceMicros.merge(span.evidence(), span.duration(), Long::sum);
				if (span.evidence().supported) supportedByLabel.merge(span.label(), span.duration(), Long::sum);
			}
		}
	}

	public static void main(String[] args) throws Exception {
		publish(Path.of(args[0]), Path.of(args[1]), path -> {
			var events = new GameplayEvents();
			return new Source(PacketScan.read(path.getParent(), path, events), events);
		});
	}

	static void publish(Path manifest, Path output, Reader reader) throws Exception {
		if (Files.exists(output)) throw new IOException("Use a new output directory");
		byte[] bytes = Files.readAllBytes(manifest);
		Summary summary = new Summary();
		summary.manifestSha256 = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
		Path parent = Files.createDirectories(output.toAbsolutePath().getParent());
		Path staging = Files.createTempDirectory(parent, ".labels-");
		try {
			writeRows(staging, bytes, summary, reader);
			if (summary.clips == 0) throw new IOException("Empty manifest");
			String report = new GsonBuilder().setPrettyPrinting().create().toJson(summary);
			Files.writeString(staging.resolve("summary.json"), report + "\n");
			Files.move(staging, output);
			System.out.println(report);
		} catch (Exception error) {
			Files.deleteIfExists(staging.resolve("labels.jsonl.gz"));
			Files.deleteIfExists(staging.resolve("summary.json"));
			Files.deleteIfExists(staging);
			throw error;
		}
	}

	private static void writeRows(Path staging, byte[] bytes, Summary summary, Reader reader) throws IOException {
		var lines = new String(bytes, UTF_8).lines().toList();
		try (var out = new BufferedWriter(new OutputStreamWriter(
				new GZIPOutputStream(Files.newOutputStream(staging.resolve("labels.jsonl.gz"))), UTF_8))) {
			var seen = new HashSet<Path>();
			Path current = null;
			Source source = null;
			long end = 0;
			for (String line : lines) {
				var clip = JSON.fromJson(line, RecordingClip.class);
				Path file = Path.of(clip.source());
				if (!file.equals(current)) {
					if (!file.isAbsolute() || !seen.add(file)) throw new IOException("Expected a grouped filter manifest");
					source = reader.read(file);
					current = file;
					summary.recordings++;
					end = 0;
					if (summary.recordings % 500 == 0) System.out.println("Recordings: " + summary.recordings);
				}
				PacketScan.Result scan = source.scan();
				if (scan.problem() != null || !clip.connection().equals(scan.connection()) || clip.startMicros() < end
					|| clip.endMicros() > scan.activity().playableEnd(scan.end())) {
					throw new IOException("Clip overlaps or does not match its recording: " + clip);
				}
				end = clip.endMicros();
				Row row = GameplayLabels.classify(clip, scan.activity(), source.events());
				summary.add(row);
				JSON.toJson(row, out);
				out.newLine();
			}
		}
	}
}
