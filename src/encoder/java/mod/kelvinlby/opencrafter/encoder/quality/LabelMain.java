package mod.kelvinlby.opencrafter.encoder.quality;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import mod.kelvinlby.opencrafter.encoder.config.LabelConfig;
import mod.kelvinlby.opencrafter.encoder.format.RecordingClip;
import mod.kelvinlby.opencrafter.encoder.quality.GameplayLabels.Evidence;
import mod.kelvinlby.opencrafter.encoder.quality.GameplayLabels.Label;
import mod.kelvinlby.opencrafter.encoder.quality.GameplayLabels.Row;
import org.jspecify.annotations.Nullable;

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

	private record Options(Path manifest, Path output, LabelConfig config, @Nullable Path viaCache) {
	}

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
		Options opts = parseArgs(args);
		Path viaCache = opts.viaCache() != null
			? opts.viaCache()
			: opts.output().toAbsolutePath().normalize().resolveSibling(opts.output().getFileName() + ".via-cache");
		LabelConfig config = opts.config();
		publish(opts.manifest(), opts.output(), config, path -> {
			var events = new GameplayEvents(config);
			return new Source(PacketScan.read(path.getParent(), path, events, false, config.via, viaCache), events);
		});
	}

	private static Options parseArgs(String[] args) throws IOException {
		if (args.length == 0) {
			throw new IllegalArgumentException(
				"Usage: LabelMain <clips.jsonl> <output> OR --input <clips.jsonl> --output <dir> [--config <label.json>] [--via-cache <dir>]");
		}
		boolean flagMode = false;
		for (String arg : args) {
			if (arg.startsWith("--")) {
				flagMode = true;
				break;
			}
		}
		if (!flagMode) {
			if (args.length < 2) {
				throw new IllegalArgumentException("Expected 2 positional arguments: <clips.jsonl> <output>");
			}
			return new Options(Path.of(args[0]), Path.of(args[1]), new LabelConfig(), null);
		}
		Path input = null;
		Path output = null;
		Path viaCache = null;
		LabelConfig config = new LabelConfig();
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
				case "--config" -> config = LabelConfig.load(Path.of(value));
				case "--via-cache" -> viaCache = Path.of(value);
				default -> throw new IllegalArgumentException("Unknown option " + key);
			}
		}
		if (input == null || output == null) {
			throw new IllegalArgumentException("Need --input and --output");
		}
		return new Options(input, output, config.validated(), viaCache);
	}

	static void publish(Path manifest, Path output, Reader reader) throws Exception {
		publish(manifest, output, new LabelConfig(), reader);
	}

	static void publish(Path manifest, Path output, LabelConfig config, Reader reader) throws Exception {
		config.validated();
		if (Files.exists(output)) throw new IOException("Use a new output directory");
		byte[] bytes = Files.readAllBytes(manifest);
		Summary summary = new Summary();
		summary.manifestSha256 = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
		Path parent = Files.createDirectories(output.toAbsolutePath().getParent());
		Path staging = Files.createTempDirectory(parent, ".labels-");
		try {
			writeRows(staging, bytes, summary, config, reader);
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

	private static void writeRows(Path staging, byte[] bytes, Summary summary, LabelConfig config, Reader reader) throws IOException {
		var lines = new String(bytes, UTF_8).lines().filter(line -> !line.isBlank()).toList();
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
				if (scan.problem() != null || !connectionMatches(clip.connection(), scan.connection()) || clip.startMicros() < end
					|| clip.endMicros() > scan.activity().playableEnd(scan.end())) {
					throw new IOException("Clip overlaps or does not match its recording: " + clip);
				}
				end = clip.endMicros();
				Row row = GameplayLabels.classify(clip, scan.activity(), source.events(), config);
				summary.add(row);
				JSON.toJson(row, out);
				out.newLine();
			}
		}
	}

	static boolean connectionMatches(@Nullable String clipConnection, @Nullable String scanConnection) {
		if (clipConnection == null || scanConnection == null) {
			return false;
		}
		if (clipConnection.equals(scanConnection)) {
			return true;
		}
		if (clipConnection.startsWith("file:") && scanConnection.startsWith("file:")) {
			String clipPath = clipConnection.substring("file:".length()).replace('\\', '/');
			String scanPath = scanConnection.substring("file:".length()).replace('\\', '/');
			return clipPath.equals(scanPath) || clipPath.endsWith("/" + scanPath);
		}
		return false;
	}
}
