package mod.kelvinlby.opencrafter.encoder.cut;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import mod.kelvinlby.opencrafter.encoder.config.CutConfig;
import mod.kelvinlby.opencrafter.encoder.format.AtomicFiles;
import mod.kelvinlby.opencrafter.encoder.format.Recording;
import mod.kelvinlby.opencrafter.encoder.format.RecordingClip;
import org.jspecify.annotations.Nullable;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * In-place clip cutter CLI ({@code ./gradlew cutRecordings} / {@code opencrafter cut}).
 *
 * <p>Reads a {@code clips.jsonl} manifest, splits each source recording in place into standalone
 * TPS-aligned clip {@code .mcrec} files, verifies every written clip before deleting its source
 * recording, atomically rewrites {@code clips.jsonl} (and optional {@code labels.jsonl.gz}), and
 * optionally prunes zero-clip recordings inside {@code --packets}.
 *
 * <p>Fail-fast safety: any recording that encounters an uncertain, corrupt, or unknown packet
 * fails without modifying or deleting that recording, and keeps its original manifest entries.
 */
public final class CutMain {
	private static final Gson JSON = new GsonBuilder().disableHtmlEscaping().create();
	private static final Gson PRETTY = new GsonBuilder().disableHtmlEscaping().setPrettyPrinting().create();

	public record Options(
		Path clipsManifest,
		@Nullable Path packetsDir,
		@Nullable Path labelsPath,
		int workers,
		CutConfig config,
		@Nullable Path viaCache
	) {
	}

	public static final class Summary {
		public long recordingsPlanned;
		public long recordingsCut;
		public long recordingsAlreadyCut;
		public long recordingsFailed;
		public long clipsWritten;
		public long zeroClipRecordingsDeleted;
		public long originalBytes;
		public long newBytes;
		public long zeroClipReclaimedBytes;
		public long totalReclaimedBytes;
		public double savedPercent;
		public final Map<String, String> errors = new LinkedHashMap<>();
	}

	private record ManifestEntry(int lineIndex, Path resolvedSource, RecordingClip clip) {
	}

	private CutMain() {
	}

	public static void main(String[] args) throws Exception {
		Options opts = parseArgs(args);
		Summary summary = run(opts);
		System.out.println(PRETTY.toJson(summary));
		if (summary.recordingsFailed > 0) {
			System.exit(1);
		}
	}

	public static Summary run(Options opts) throws Exception {
		opts.config().validated();
		Path manifest = opts.clipsManifest().toAbsolutePath().normalize();
		if (!Files.isRegularFile(manifest)) {
			throw new IOException("clips.jsonl does not exist: " + manifest);
		}
		if (opts.labelsPath() != null && !Files.isRegularFile(opts.labelsPath())) {
			throw new IOException("labels file does not exist: " + opts.labelsPath());
		}
		if (opts.packetsDir() != null && !Files.isDirectory(opts.packetsDir())) {
			throw new IOException("packets directory does not exist: " + opts.packetsDir());
		}

		List<ManifestEntry> entries = loadManifest(manifest);
		if (entries.isEmpty()) {
			throw new CutException("clips.jsonl is empty: " + manifest);
		}

		if (opts.labelsPath() != null) {
			requireLabelsMatchManifest(opts.labelsPath().toAbsolutePath().normalize(), manifest, entries);
		}
		// Taken before anything is written: recordings that arrived after the selection were never filtered.
		FileTime selectionTime = Files.getLastModifiedTime(manifest);

		// Group clips by resolved source recording while preserving original manifest line indices.
		LinkedHashMap<Path, List<ManifestEntry>> grouped = new LinkedHashMap<>();
		for (ManifestEntry entry : entries) {
			grouped.computeIfAbsent(entry.resolvedSource(), k -> new ArrayList<>()).add(entry);
		}

		Path viaCache = opts.viaCache() != null
			? opts.viaCache().toAbsolutePath().normalize()
			: manifest.resolveSibling(".cut-via-cache");

		Summary summary = new Summary();
		summary.recordingsPlanned = grouped.size();

		RecordingClip[] updatedLines = new RecordingClip[entries.size()];
		for (ManifestEntry e : entries) {
			updatedLines[e.lineIndex()] = e.clip();
		}
		Map<ClipKey, ClipCutter.CutClipResult> remapByKey = new HashMap<>();
		Set<Path> protectedFiles = new HashSet<>();
		Set<Path> deletedOriginals = new HashSet<>();

		int threads = Math.max(1, opts.workers());
		CutJournal journal = CutJournal.open(manifest);
		try (journal; var pool = Executors.newFixedThreadPool(threads)) {
			List<Future<GroupOutcome>> futures = new ArrayList<>(grouped.size());
			for (var group : grouped.entrySet()) {
				Path source = group.getKey();
				List<ManifestEntry> groupEntries = group.getValue();
				futures.add(pool.submit(() -> cutGroup(source, groupEntries, opts.config(), viaCache, journal)));
			}

			for (Future<GroupOutcome> f : futures) {
				GroupOutcome outcome = f.get();
				if (outcome.error != null) {
					summary.recordingsFailed++;
					summary.errors.put(outcome.source.toString(), outcome.error);
					// Protect original files so pruning never touches a failed recording!
					protectedFiles.add(outcome.source);
					try {
						protectedFiles.addAll(Recording.open(outcome.source).sourceFiles());
					} catch (IOException ignored) {
					}
					continue;
				}
				ClipCutter.RecordingCutResult res = outcome.result;
				summary.originalBytes += res.originalBytes();
				summary.newBytes += res.newBytes();
				if (res.alreadyCut()) {
					summary.recordingsAlreadyCut++;
				} else {
					summary.recordingsCut++;
				}
				deletedOriginals.addAll(res.deletedSourceFiles());
				for (int i = 0; i < res.clips().size(); i++) {
					ClipCutter.CutClipResult cr = res.clips().get(i);
					ManifestEntry me = outcome.sortedEntries.get(i);
					updatedLines[me.lineIndex()] = cr.newClip();
					remapByKey.put(ClipKey.of(me.resolvedSource(), cr.originalClip()), cr);
					protectedFiles.add(cr.outputFile().toAbsolutePath().normalize());
					summary.clipsWritten++;
				}
			}
		}

		// Labels first: they are matched by the old clips, which an interrupted run can still look up.
		if (opts.labelsPath() != null && !remapByKey.isEmpty()) {
			rewriteLabelsAtomically(opts.labelsPath().toAbsolutePath().normalize(), manifest, remapByKey);
		}
		writeManifestAtomically(manifest, updatedLines);
		journal.discard();

		// Clean up dangling symlinks in sibling whole/ directory pointing to deleted originals
		Path wholeDir = manifest.resolveSibling("whole");
		if (Files.isDirectory(wholeDir) && !deletedOriginals.isEmpty()) {
			cleanupDanglingSymlinks(wholeDir, deletedOriginals);
		}

		// Prune zero-clip recordings inside --packets only when explicitly requested and zero failures occurred.
		if (opts.packetsDir() != null && opts.config().pruneZeroClipRecordings && summary.recordingsFailed == 0) {
			pruneZeroClipRecordings(opts.packetsDir().toAbsolutePath().normalize(), protectedFiles, selectionTime, summary);
		}

		summary.totalReclaimedBytes = Math.max(0L, summary.originalBytes - summary.newBytes) + summary.zeroClipReclaimedBytes;
		long totalBefore = summary.originalBytes + summary.zeroClipReclaimedBytes;
		summary.savedPercent = totalBefore > 0 ? (100.0 * summary.totalReclaimedBytes / totalBefore) : 0.0;

		Path summaryPath = manifest.resolveSibling("cut-summary.json");
		Path summaryTmp = manifest.resolveSibling(".cut-summary.json.tmp");
		Files.writeString(summaryTmp, PRETTY.toJson(summary) + "\n", StandardCharsets.UTF_8);
		AtomicFiles.moveReplacing(summaryTmp, summaryPath);
		return summary;
	}

	private record GroupOutcome(Path source, List<ManifestEntry> sortedEntries,
								ClipCutter.@Nullable RecordingCutResult result, @Nullable String error) {
	}

	private static GroupOutcome cutGroup(Path source, List<ManifestEntry> entries, CutConfig config, Path viaCache,
										 CutJournal journal) {
		List<ManifestEntry> sorted = new ArrayList<>(entries);
		sorted.sort(Comparator.comparingLong(e -> e.clip().startMicros()));
		List<RecordingClip> clips = sorted.stream().map(ManifestEntry::clip).toList();
		try {
			ClipCutter.RecordingCutResult res = journal.finished(source, clips);
			if (res == null) {
				res = ClipCutter.cutRecordingInPlace(source, clips, config, viaCache, journal::record);
			} else if (Files.exists(source)) {
				// Interrupted between the journal entry and the deletion.
				ClipCutter.deleteSourceFiles(source, Recording.open(source).sourceFiles());
			}
			return new GroupOutcome(source, sorted, res, null);
		} catch (Exception e) {
			String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
			return new GroupOutcome(source, sorted, null, msg);
		}
	}

	private static List<ManifestEntry> loadManifest(Path manifest) throws IOException {
		List<ManifestEntry> entries = new ArrayList<>();
		List<String> lines = Files.readAllLines(manifest, StandardCharsets.UTF_8);
		int index = 0;
		for (String raw : lines) {
			if (raw.isBlank()) {
				continue;
			}
			RecordingClip clip;
			try {
				clip = JSON.fromJson(raw, RecordingClip.class);
			} catch (RuntimeException e) {
				throw new CutException("Invalid JSON line in " + manifest + ": " + raw, e);
			}
			if (clip == null) {
				throw new CutException("Null clip entry in " + manifest);
			}
			Path resolved = manifest.resolveSibling(clip.source()).toAbsolutePath().normalize();
			entries.add(new ManifestEntry(index++, resolved, clip));
		}
		return entries;
	}

	private static void writeManifestAtomically(Path manifest, RecordingClip[] clips) throws IOException {
		Path tmp = manifest.resolveSibling("." + manifest.getFileName() + ".tmp");
		try (BufferedWriter w = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8)) {
			for (RecordingClip clip : clips) {
				w.write(JSON.toJson(clip));
				w.newLine();
			}
		} catch (IOException e) {
			Files.deleteIfExists(tmp);
			throw e;
		}
		AtomicFiles.moveReplacing(tmp, manifest);
	}

	/** Labels of an older selection would keep pointing at recordings that no longer exist. */
	private static void requireLabelsMatchManifest(Path labelsFile, Path manifest, List<ManifestEntry> entries) throws IOException {
		Set<ClipKey> clips = new HashSet<>();
		for (ManifestEntry entry : entries) {
			clips.add(ClipKey.of(entry.resolvedSource(), entry.clip()));
		}
		try (BufferedReader in = new BufferedReader(new InputStreamReader(
				new GZIPInputStream(Files.newInputStream(labelsFile)), StandardCharsets.UTF_8))) {
			String line;
			while ((line = in.readLine()) != null) {
				if (line.isBlank()) {
					continue;
				}
				RecordingClip clip = JSON.fromJson(JsonParser.parseString(line).getAsJsonObject().get("clip"), RecordingClip.class);
				if (clip != null && !clips.contains(ClipKey.of(manifest.resolveSibling(clip.source()).toAbsolutePath().normalize(), clip))
					&& Files.exists(manifest.resolveSibling(clip.source()))) {
					throw new CutException("Labels do not belong to this clips.jsonl, relabel first: " + clip);
				}
			}
		}
	}

	private static void rewriteLabelsAtomically(Path labelsFile, Path manifest,
												Map<ClipKey, ClipCutter.CutClipResult> remap) throws IOException {
		Path tmp = labelsFile.resolveSibling("." + labelsFile.getFileName() + ".tmp");
		try (BufferedReader in = new BufferedReader(new InputStreamReader(
				new GZIPInputStream(Files.newInputStream(labelsFile)), StandardCharsets.UTF_8));
			 BufferedWriter out = new BufferedWriter(new OutputStreamWriter(
				new GZIPOutputStream(Files.newOutputStream(tmp)), StandardCharsets.UTF_8))) {
			String line;
			while ((line = in.readLine()) != null) {
				if (line.isBlank()) {
					continue;
				}
				JsonObject row = JsonParser.parseString(line).getAsJsonObject();
				JsonObject clipObj = row.getAsJsonObject("clip");
				if (clipObj != null) {
					RecordingClip oldClip = JSON.fromJson(clipObj, RecordingClip.class);
					Path resolved = manifest.resolveSibling(oldClip.source()).toAbsolutePath().normalize();
					ClipCutter.CutClipResult cr = remap.get(ClipKey.of(resolved, oldClip));
					if (cr != null) {
						row.add("clip", JSON.toJsonTree(cr.newClip()));
						long shift = cr.timeShiftMicros();
						JsonArray spans = row.getAsJsonArray("spans");
						if (spans != null) {
							for (JsonElement el : spans) {
								JsonObject span = el.getAsJsonObject();
								if (span.has("startMicros")) {
									span.addProperty("startMicros", span.get("startMicros").getAsLong() - shift);
								}
								if (span.has("endMicros")) {
									span.addProperty("endMicros", span.get("endMicros").getAsLong() - shift);
								}
							}
						}
					}
				}
				out.write(JSON.toJson(row));
				out.newLine();
			}
		} catch (IOException | RuntimeException e) {
			Files.deleteIfExists(tmp);
			throw e instanceof IOException ioe ? ioe : new CutException("Failed rewriting labels " + labelsFile, e);
		}
		AtomicFiles.moveReplacing(tmp, labelsFile);
	}

	private static void pruneZeroClipRecordings(Path packetsDir, Set<Path> protectedFiles,
												FileTime selectionTime, Summary summary) throws IOException {
		List<Path> found = findFinalizedRecordings(packetsDir);
		for (Path recPath : found) {
			Path abs = recPath.toAbsolutePath().normalize();
			if (protectedFiles.contains(abs)) {
				continue;
			}
			Recording rec;
			try {
				rec = Recording.open(abs);
			} catch (IOException e) {
				continue;
			}
			boolean anyProtected = false;
			for (Path sf : rec.sourceFiles()) {
				if (protectedFiles.contains(sf.toAbsolutePath().normalize())) {
					anyProtected = true;
					break;
				}
			}
			if (anyProtected || arrivedAfter(rec, selectionTime)) {
				continue;
			}
			long bytes = rec.storedBytes();
			if (Files.isDirectory(abs)) {
				ClipCutter.deleteDirectoryRecursively(abs);
			} else {
				for (Path sf : rec.sourceFiles()) {
					Files.deleteIfExists(sf);
				}
			}
			summary.zeroClipRecordingsDeleted++;
			summary.zeroClipReclaimedBytes += bytes;
		}
	}

	/** Uses the inode change time: a sync tool restores old modification times on files it just copied. */
	private static boolean arrivedAfter(Recording recording, FileTime selectionTime) throws IOException {
		boolean unix = recording.path().getFileSystem().supportedFileAttributeViews().contains("unix");
		for (Path file : recording.sourceFiles()) {
			FileTime time = unix ? (FileTime) Files.getAttribute(file, "unix:ctime") : Files.getLastModifiedTime(file);
			if (time.compareTo(selectionTime) > 0) {
				return true;
			}
		}
		return false;
	}

	private static List<Path> findFinalizedRecordings(Path root) throws IOException {
		List<Path> found = new ArrayList<>();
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
				if (!name.startsWith(".") && !name.endsWith(".part") && !name.endsWith(".tmp")
					&& Recording.looksLikeRecording(file)) {
					found.add(file);
				}
				return FileVisitResult.CONTINUE;
			}
		});
		return found.stream().distinct().sorted().toList();
	}

	private static void cleanupDanglingSymlinks(Path wholeDir, Set<Path> deletedOriginals) throws IOException {
		Files.walkFileTree(wholeDir, new SimpleFileVisitor<>() {
			@Override
			public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
				if (Files.isSymbolicLink(file)) {
					Path target = Files.readSymbolicLink(file);
					Path resolved = file.getParent().resolve(target).toAbsolutePath().normalize();
					if (deletedOriginals.contains(resolved) && !Files.exists(file)) {
						Files.deleteIfExists(file);
					}
				}
				return FileVisitResult.CONTINUE;
			}
		});
	}

	private record ClipKey(Path source, String connection, long startMicros, long endMicros) {
		static ClipKey of(Path resolvedSource, RecordingClip clip) {
			return new ClipKey(resolvedSource, clip.connection(), clip.startMicros(), clip.endMicros());
		}
	}

	static Options parseArgs(String[] args) throws IOException {
		if (args.length == 0) {
			throw new IllegalArgumentException(
				"Usage: CutMain --clips <clips.jsonl> [--packets <packets_dir>] [--labels <labels.jsonl.gz>] [--workers N] [--config <cut.json>] [--via-cache <dir>]");
		}
		Path clips = null;
		Path packets = null;
		Path labels = null;
		int workers = 2;
		CutConfig config = new CutConfig();
		Path viaCache = null;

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
				case "--clips", "--input" -> clips = Path.of(value);
				case "--packets" -> packets = Path.of(value);
				case "--labels" -> labels = Path.of(value);
				case "--workers" -> workers = Integer.parseInt(value);
				case "--config" -> config = CutConfig.load(Path.of(value));
				case "--via-cache" -> viaCache = Path.of(value);
				default -> throw new IllegalArgumentException("Unknown option " + key);
			}
		}
		if (clips == null) {
			throw new IllegalArgumentException("Need --clips <clips.jsonl>");
		}
		return new Options(clips, packets, labels, Math.max(1, workers), config.validated(), viaCache);
	}
}
