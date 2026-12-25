package mod.kelvinlby.opencrafter.encoder.cut;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import mod.kelvinlby.opencrafter.encoder.config.CutConfig;
import mod.kelvinlby.opencrafter.encoder.format.AtomicFiles;
import mod.kelvinlby.opencrafter.encoder.format.EncoderVersion;
import mod.kelvinlby.opencrafter.encoder.format.McrecFormat;
import mod.kelvinlby.opencrafter.encoder.format.McrecHeader;
import mod.kelvinlby.opencrafter.encoder.format.Phase;
import mod.kelvinlby.opencrafter.encoder.format.Rec;
import mod.kelvinlby.opencrafter.encoder.format.Recording;
import mod.kelvinlby.opencrafter.encoder.format.RecordingClip;
import mod.kelvinlby.opencrafter.encoder.format.RecordingReader;
import mod.kelvinlby.opencrafter.encoder.format.SegmentReader;
import mod.kelvinlby.opencrafter.encoder.format.SegmentWriter;
import mod.kelvinlby.opencrafter.encoder.translate.ProtocolNormalizer;
import mod.kelvinlby.opencrafter.encoder.translate.RecordingTranslator;
import mod.kelvinlby.opencrafter.encoder.translate.TranslationException;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Splits a single finalized recording into standalone self-contained clip {@code .mcrec} files
 * with TPS-aligned timemarks, verifies every written clip, and atomically replaces the source
 * recording in place.
 *
 * <p>Fail-fast safety guarantee: if ANY validation, decoding, writing, or read-back verification
 * step fails, all temporary outputs are deleted and the original source files remain untouched.
 */
public final class ClipCutter {
	private ClipCutter() {
	}

	/** One original clip mapped to its new standalone {@code .mcrec} file and shifted interval. */
	public record CutClipResult(
		RecordingClip originalClip,
		RecordingClip newClip,
		Path outputFile,
		long timeShiftMicros,
		double tps,
		long outputBytes
	) {
	}

	/** Result of cutting all clips belonging to one source recording. */
	public record RecordingCutResult(
		Path originalSource,
		long originalBytes,
		long newBytes,
		boolean alreadyCut,
		List<Path> deletedSourceFiles,
		List<CutClipResult> clips
	) {
	}

	/** Called with the finished clips right before the original recording is deleted; throwing keeps it. */
	@FunctionalInterface
	interface BeforeDelete {
		void accept(RecordingCutResult result) throws IOException;
	}

	public static RecordingCutResult cutRecordingInPlace(Path sourcePath, List<RecordingClip> clips,
														 CutConfig config, Path viaCacheRoot) throws IOException {
		return cutRecordingInPlace(sourcePath, clips, config, viaCacheRoot, result -> {
		});
	}

	/**
	 * Splits {@code sourcePath} in place into one standalone {@code .mcrec} file per clip in
	 * {@code clips} (which must be sorted and non-overlapping for this source).
	 */
	static RecordingCutResult cutRecordingInPlace(Path sourcePath, List<RecordingClip> clips, CutConfig config,
												  Path viaCacheRoot, BeforeDelete beforeDelete) throws IOException {
		config.validated();
		if (clips.isEmpty()) {
			throw new CutException("No clips provided for " + sourcePath);
		}
		Path absSource = sourcePath.toAbsolutePath().normalize();
		if (!Files.exists(absSource)) {
			throw new CutException("Source recording does not exist: " + absSource);
		}

		Recording original = Recording.open(absSource);
		for (var seg : original.segments()) {
			if (seg.name().endsWith(".part")) {
				throw new CutException("Refusing to cut unfinished .part segment: " + seg.name());
			}
		}
		long originalBytes = original.storedBytes();
		List<Path> originalFiles = original.sourceFiles();

		McrecHeader firstHeader;
		try (RecordingReader peek = original.reader()) {
			firstHeader = peek.header();
		}

		// Idempotency: if this file was already produced by ClipCutter and matches the single clip, skip cleanly.
		if (isAlreadyCutMatching(absSource, firstHeader, clips, originalBytes)) {
			RecordingClip clip = clips.getFirst();
			double tps = firstHeader.json().getAsJsonObject("cut").has("tps")
				? firstHeader.json().getAsJsonObject("cut").get("tps").getAsDouble()
				: config.defaultTps;
			return new RecordingCutResult(absSource, originalBytes, originalBytes, true, List.of(),
				List.of(new CutClipResult(clip, clip, absSource, 0L, tps, originalBytes)));
		}

		validateClipsAgainstHeader(absSource, firstHeader, clips);

		// Optional Via translation for non-26.3 recordings (never mutates original on failure)
		Recording active = original;
		boolean translated = false;
		Path tempViaFile = null;
		int nativeProtocol = EncoderVersion.protocolVersion();
		if (ProtocolNormalizer.needsTranslation(firstHeader, nativeProtocol)) {
			if (!config.via.enabled) {
				throw new CutException("Unsupported protocol " + firstHeader.protocolVersion()
					+ " (expected " + nativeProtocol + ") and Via translation is disabled: " + absSource);
			}
			Path cacheDir = RecordingTranslator.resolveCacheDir(config.via, viaCacheRoot);
			Path target = RecordingTranslator.cacheTarget(cacheDir, absSource);
			Path viaWork = cacheDir.resolve(".via");
			try {
				RecordingTranslator.Translated res = RecordingTranslator.ensureNative(original, firstHeader, target, viaWork, config.via);
				active = Recording.open(res.playable());
				translated = res.translated();
				if (config.via.cacheDir == null || config.via.cacheDir.isBlank()) {
					tempViaFile = res.playable();
				}
			} catch (TranslationException e) {
				throw new CutException("Via translation failed for " + absSource + ": " + e.getMessage(), e);
			}
		}

		boolean isArchiveOrDir = Files.isDirectory(absSource) || absSource.getFileName().toString().endsWith(".tar");
		Path parentDir = absSource.getParent();
		if (parentDir == null) {
			throw new CutException("Source recording has no parent directory: " + absSource);
		}
		String baseStem = Recording.baseName(absSource);

		List<PlannedClip> planned = planClips(parentDir, baseStem, clips, config);
		List<Path> createdStagedFiles = new ArrayList<>();
		List<Path> promotedFiles = new ArrayList<>();
		try {
			List<CutClipResult> cutResults = executeSinglePassCut(active, absSource, isArchiveOrDir, translated,
				planned, config, createdStagedFiles);

			// Verify every written clip BEFORE replacing or deleting anything!
			if (config.verifyOutput) {
				for (int i = 0; i < cutResults.size(); i++) {
					verifyWrittenClip(planned.get(i).stagedFile, cutResults.get(i));
				}
			}

			// Promote staged files atomically to their final clip filenames
			List<CutClipResult> finalResults = new ArrayList<>(cutResults.size());
			long totalNewBytes = 0;
			for (int i = 0; i < planned.size(); i++) {
				PlannedClip pc = planned.get(i);
				CutClipResult cr = cutResults.get(i);
				if (Files.exists(pc.finalFile)) {
					throw new CutException("Target clip file already exists (refusing to overwrite): " + pc.finalFile);
				}
				forceToDisk(pc.stagedFile);
				AtomicFiles.moveReplacing(pc.stagedFile, pc.finalFile);
				promotedFiles.add(pc.finalFile);
				long size = Files.size(pc.finalFile);
				totalNewBytes += size;
				finalResults.add(new CutClipResult(
					cr.originalClip(),
					new RecordingClip(pc.finalFile.toString(), cr.newClip().connection(),
						cr.newClip().startMicros(), cr.newClip().endMicros()),
					pc.finalFile,
					cr.timeShiftMicros(),
					cr.tps(),
					size
				));
			}

			forceToDisk(parentDir);
			beforeDelete.accept(new RecordingCutResult(absSource, originalBytes, totalNewBytes, false, List.of(), finalResults));
			// The clips and the journal entry are on disk. From here on a failure must not roll the clips back.
			promotedFiles.clear();
			List<Path> deleted = deleteSourceFiles(absSource, originalFiles);
			return new RecordingCutResult(absSource, originalBytes, totalNewBytes, false, deleted, finalResults);
		} catch (Throwable t) {
			// Roll back any staged or promoted clip files so the original recording stays 100% intact.
			for (Path p : createdStagedFiles) {
				deleteQuietly(p);
				deleteQuietly(p.resolveSibling(p.getFileName() + ".tmp"));
			}
			for (Path p : promotedFiles) {
				deleteQuietly(p);
			}
			if (t instanceof CutException ce) {
				throw ce;
			}
			if (t instanceof IOException ioe) {
				throw new CutException("Failed cutting " + absSource + ": " + ioe.getMessage(), ioe);
			}
			throw new CutException("Unexpected error cutting " + absSource + ": " + t.getMessage(), t);
		} finally {
			if (tempViaFile != null) {
				deleteQuietly(tempViaFile);
			}
		}
	}

	private static List<CutClipResult> executeSinglePassCut(Recording active, Path absSource,
															boolean isArchiveOrDir, boolean translated,
															List<PlannedClip> planned, CutConfig config,
															List<Path> createdStagedFiles) throws IOException {
		int nativeProtocol = EncoderVersion.protocolVersion();
		List<Recording.SegmentSource> parts = active.segments();
		if (parts.isEmpty()) {
			throw new CutException("Recording has no segments: " + absSource);
		}

		WorldStateTracker state = new WorldStateTracker(config.defaultTps);
		List<Rec> rawPrefixBuffer = new ArrayList<>();
		boolean keepPrefixBuffer = true;

		int nextToOpen = 0;
		List<ActiveWriter> activeWriters = new ArrayList<>();
		// Complete clips that end on a slot switch whose fate the rest of the recording decides.
		List<ActiveWriter> awaitingSlotUse = new ArrayList<>();
		CutClipResult[] results = new CutClipResult[planned.size()];
		McrecHeader firstHeader = null;
		long lastTime = -1;
		long recordingEnd = 0;

		try {
			for (int s = 0; s < parts.size(); s++) {
				var part = parts.get(s);
				if (part.name().endsWith(".part")) {
					throw new CutException("Unfinished segment in recording: " + part.name());
				}
				try (SegmentReader reader = SegmentReader.open(part.name(), part.opener().open())) {
					McrecHeader segHeader = reader.header();
					if (segHeader.protocolVersion() != nativeProtocol) {
						throw new CutException("Unexpected protocol " + segHeader.protocolVersion()
							+ " in segment " + part.name() + " (expected " + nativeProtocol + ")");
					}
					if (s == 0) {
						firstHeader = segHeader;
					}
					Rec rec;
					while ((rec = reader.next()) != null) {
						if (lastTime >= 0 && rec.timeMicros() < lastTime) {
							throw new CutException("Non-monotonic record timestamp (" + rec.timeMicros()
								+ " < " + lastTime + ") in " + absSource);
						}
						lastTime = rec.timeMicros();
						recordingEnd = lastTime;

						// Open any clip whose keepStartMicros has been reached (never mid-bundle, and if the
						// player is mid-respawn with zero loaded chunks during preroll, wait until terrain loads!).
						while (nextToOpen < planned.size() && state.seenPlayerLoaded() && !state.inBundle()) {
							PlannedClip pc = planned.get(nextToOpen);
							long desiredKeepStart = pc.keepStartMicros(state.loadedMicros());
							if (rec.timeMicros() < desiredKeepStart) {
								break;
							}
							boolean fastPath = desiredKeepStart <= state.loadedMicros();
							if (!fastPath && state.liveChunkCount() == 0 && rec.timeMicros() < pc.clip.startMicros()) {
								// Player is mid-dimension-transition during preroll; defer snapshot until new dimension chunks arrive.
								break;
							}
							long effectiveKeepStart = fastPath
								? desiredKeepStart
								: Math.min(pc.clip.startMicros(), Math.max(desiredKeepStart, rec.timeMicros()));
							nextToOpen++;
							ActiveWriter aw = openClipWriter(pc, effectiveKeepStart, firstHeader, absSource, state, rawPrefixBuffer, createdStagedFiles);
							activeWriters.add(aw);
							rawPrefixBuffer.clear();
							keepPrefixBuffer = false;
						}

						// Close any active clip whose keepEndMicros has been passed (never mid-bundle!)
						if (!state.inBundle() && !activeWriters.isEmpty()) {
							var it = activeWriters.iterator();
							while (it.hasNext()) {
								ActiveWriter aw = it.next();
								if (rec.timeMicros() >= aw.plan.keepEndMicros) {
									it.remove();
									if (state.heldSlots().undecided()) {
										awaitingSlotUse.add(aw);
									} else {
										results[aw.plan.index] = aw.finish();
									}
								}
							}
						}

						HeldSlotTracker.Change slotChange = state.heldSlots().accept(rec);
						if (slotChange != HeldSlotTracker.Change.NONE) {
							for (ActiveWriter aw : awaitingSlotUse) {
								if (slotChange == HeldSlotTracker.Change.USED) {
									aw.writeAfterEnd(rec);
								}
								results[aw.plan.index] = aw.finish();
							}
							awaitingSlotUse.clear();
						}

						// Feed state tracker while any clip still hasn't opened
						if (nextToOpen < planned.size()) {
							boolean wasLoaded = state.seenPlayerLoaded();
							state.accept(rec);
							if (keepPrefixBuffer) {
								if (!state.seenPlayerLoaded()) {
									rawPrefixBuffer.add(rec);
								} else if (!wasLoaded) {
									// This exact record is PlayerLoaded. If clip 0 starts at/before loadedMicros,
									// open clip 0 with everything strictly prior in rawPrefixBuffer so `rec` is
									// written exactly once below by aw.writeVerbatim(rec).
									if (planned.getFirst().keepStartMicros(state.loadedMicros()) <= state.loadedMicros()) {
										if (!state.inBundle()) {
											PlannedClip pc = planned.get(nextToOpen++);
											long effectiveKeepStart = pc.keepStartMicros(state.loadedMicros());
											ActiveWriter aw = openClipWriter(pc, effectiveKeepStart, firstHeader, absSource, state, rawPrefixBuffer, createdStagedFiles);
											activeWriters.add(aw);
											rawPrefixBuffer.clear();
											keepPrefixBuffer = false;
										} else {
											rawPrefixBuffer.add(rec);
										}
									} else {
										rawPrefixBuffer.clear();
										keepPrefixBuffer = false;
									}
								} else {
									rawPrefixBuffer.add(rec);
								}
							}
						} else if (rec.gap()) {
							throw new CutException("Recording contains packet gap at " + rec.timeMicros() + " us");
						} else if (rec.phase() == Phase.PLAY && !rec.c2s() && rec.data().length > 0 && rec.packetId() == Protocol777.S2C_BUNDLE_DELIMITER) {
							// Keep bundle balance tracked even after last clip opened so keepEnd closes cleanly.
							state.accept(rec);
						}

						// Write verbatim (time-shifted) record to all currently active clips
						for (ActiveWriter aw : activeWriters) {
							aw.writeVerbatim(rec);
						}
					}

					if (reader.truncation() != null) {
						throw new CutException("Truncated or corrupt segment " + part.name() + ": " + reader.truncation());
					}
					String expectedNext = s + 1 < parts.size() ? parts.get(s + 1).name() : null;
					if (!translated && !isArchiveOrDir) {
						if (!Objects.equals(expectedNext, reader.nextSegment())) {
							throw new CutException("Broken segment chain at " + part.name()
								+ " (expected next=" + expectedNext + ", trailer next=" + reader.nextSegment() + ")");
						}
					} else if (reader.nextSegment() != null && expectedNext != null && !expectedNext.equals(reader.nextSegment())) {
						throw new CutException("Broken segment chain at " + part.name());
					}
					recordingEnd = Math.max(recordingEnd, reader.lastMicros());
				}
			}

			if (firstHeader == null) {
				throw new CutException("Empty recording: " + absSource);
			}
			if (state.inBundle()) {
				throw new CutException("Recording ended with an unbalanced S2C bundle delimiter: " + absSource);
			}
			if (!state.seenLogin() || !state.seenPlayerLoaded()) {
				throw new CutException("Recording never finished loading world (seenLogin="
					+ state.seenLogin() + ", seenPlayerLoaded=" + state.seenPlayerLoaded() + "): " + absSource);
			}

			// Verify every clip started and finished within the actual recording duration
			if (nextToOpen < planned.size()) {
				throw new CutException("Clip " + planned.get(nextToOpen).clip
					+ " starts past end of recording (" + recordingEnd + " us)");
			}
			for (PlannedClip pc : planned) {
				if (pc.clip.endMicros() > recordingEnd) {
					throw new CutException("Clip " + pc.clip + " ends past recording end (" + recordingEnd + " us)");
				}
			}

			activeWriters.addAll(awaitingSlotUse);
			awaitingSlotUse.clear();
			// Flush and close any clips whose postroll reached EOF
			for (ActiveWriter aw : activeWriters) {
				results[aw.plan.index] = aw.finish();
			}
			activeWriters.clear();
		} finally {
			for (ActiveWriter aw : activeWriters) {
				aw.closeQuietly();
			}
			for (ActiveWriter aw : awaitingSlotUse) {
				aw.closeQuietly();
			}
		}

		List<CutClipResult> out = new ArrayList<>(results.length);
		for (int i = 0; i < results.length; i++) {
			if (results[i] == null) {
				throw new CutException("Internal error: clip " + i + " was not written");
			}
			out.add(results[i]);
		}
		return out;
	}

	private static ActiveWriter openClipWriter(PlannedClip pc, long keepStart, McrecHeader sourceHeader, Path absSource,
											   WorldStateTracker state, List<Rec> rawPrefixBuffer,
											   List<Path> createdStagedFiles) throws IOException {
		boolean fastPath = keepStart <= state.loadedMicros();

		long timeShift;
		long newClipStart;
		long newClipEnd;
		double tps = state.activeTps();
		List<Rec> prefixRecords;

		if (fastPath) {
			timeShift = 0L;
			newClipStart = pc.clip.startMicros();
			newClipEnd = pc.clip.endMicros();
			prefixRecords = List.copyOf(rawPrefixBuffer);
		} else {
			long pingMicros = sourceHeader.pingMillis() * 1000L;
			WorldStateTracker.SnapshotPrefix snap = state.buildSnapshotPrefix(keepStart, pc.clip.startMicros(), pingMicros);
			timeShift = keepStart - snap.keepStartNew();
			newClipStart = pc.clip.startMicros() - timeShift;
			newClipEnd = pc.clip.endMicros() - timeShift;
			tps = snap.tps();
			prefixRecords = snap.records();
		}

		if (newClipStart < 0 || newClipEnd <= newClipStart) {
			throw new CutException("Computed invalid shifted clip interval [" + newClipStart + ", " + newClipEnd + ")");
		}

		McrecHeader outHeader = buildCutHeader(sourceHeader, absSource, pc, newClipStart, newClipEnd, timeShift, tps, fastPath);
		createdStagedFiles.add(pc.stagedFile);
		SegmentWriter writer = new SegmentWriter(pc.stagedFile, outHeader);
		try {
			long lastWritten = -1;
			for (Rec r : prefixRecords) {
				if (lastWritten >= 0 && r.timeMicros() < lastWritten) {
					throw new CutException("Non-monotonic snapshot timestamp (" + r.timeMicros() + " < " + lastWritten + ")");
				}
				writer.write(r);
				lastWritten = r.timeMicros();
			}
			RecordingClip newClip = new RecordingClip(pc.finalFile.toString(), pc.clip.connection(), newClipStart, newClipEnd);
			return new ActiveWriter(pc, writer, newClip, timeShift, tps, lastWritten);
		} catch (Throwable t) {
			try {
				writer.close();
			} catch (IOException ignored) {
			}
			throw t;
		}
	}

	private static McrecHeader buildCutHeader(McrecHeader sourceHeader, Path absSource, PlannedClip pc,
											  long newClipStart, long newClipEnd, long timeShift,
											  double tps, boolean fastPath) {
		McrecHeader header = sourceHeader.copy();
		JsonObject json = header.json();
		json.addProperty("formatVersion", McrecFormat.FORMAT_VERSION);
		json.addProperty("protocolVersion", EncoderVersion.protocolVersion());
		json.addProperty("serverProtocolVersion", EncoderVersion.protocolVersion());
		json.addProperty("minecraftVersion", EncoderVersion.minecraftVersion());
		json.remove("serverPacketVersion");
		json.remove("protocolTable");
		json.remove("rawC2S");
		json.remove("rawProtocolVersion");
		json.remove("rawProtocolTable");
		json.remove("bootstrapRecords");
		json.addProperty("segmentStartMicros", fastPath ? sourceHeader.segmentStartMicros() : 0L);
		json.addProperty("bootstrapComplete", true);
		String origRecId = nonBlankString(json, "recordingId");
		if (origRecId != null) {
			json.addProperty("recordingId", origRecId + "_c" + pc.index);
		}
		JsonObject cutMeta = new JsonObject();
		cutMeta.addProperty("version", 1);
		cutMeta.addProperty("originalSource", absSource.getFileName().toString());
		cutMeta.addProperty("originalStartMicros", pc.clip.startMicros());
		cutMeta.addProperty("originalEndMicros", pc.clip.endMicros());
		cutMeta.addProperty("clipStartMicros", newClipStart);
		cutMeta.addProperty("clipEndMicros", newClipEnd);
		cutMeta.addProperty("timeShiftMicros", timeShift);
		cutMeta.addProperty("tps", tps);
		cutMeta.addProperty("fastPath", fastPath);
		json.add("cut", cutMeta);
		return header;
	}

	/**
	 * Reads back a written standalone clip {@code .mcrec} file and verifies structural integrity,
	 * CRC32 checksums, valid trailer, monotonic clock, {@code Login}, {@code PlayerLoaded}, terrain,
	 * balanced bundles, and full coverage of {@code [newClip.startMicros, newClip.endMicros)}.
	 */
	static void verifyWrittenClip(Path clipFile, CutClipResult result) throws IOException {
		boolean seenLogin = false;
		boolean seenLoaded = false;
		boolean seenChunk = false;
		boolean inBundle = false;
		long loadedMicros = -1;
		long lastTime = -1;
		long records = 0;
		long clipRecords = 0;

		try (SegmentReader reader = SegmentReader.open(clipFile.getFileName().toString(), Files.newInputStream(clipFile))) {
			McrecHeader header = reader.header();
			if (header.protocolVersion() != EncoderVersion.protocolVersion()) {
				throw new CutException("Verification failed: wrong protocol " + header.protocolVersion() + " in " + clipFile);
			}
			Rec rec;
			while ((rec = reader.next()) != null) {
				if (rec.gap()) {
					throw new CutException("Verification failed: unexpected gap marker in " + clipFile);
				}
				if (lastTime >= 0 && rec.timeMicros() < lastTime) {
					throw new CutException("Verification failed: non-monotonic clock in " + clipFile);
				}
				lastTime = rec.timeMicros();
				records++;
				if (result.newClip().contains(rec.timeMicros())) {
					clipRecords++;
				}
				if (rec.phase() == Phase.PLAY && rec.data().length > 0) {
					int pid = rec.packetId();
					if (!rec.c2s()) {
						if (pid == Protocol777.S2C_BUNDLE_DELIMITER) {
							inBundle = !inBundle;
						} else if (pid == Protocol777.S2C_LOGIN) {
							seenLogin = true;
						} else if (pid == Protocol777.S2C_LEVEL_CHUNK_WITH_LIGHT) {
							seenChunk = true;
						}
					} else if (pid == Protocol777.C2S_PLAYER_LOADED && !seenLoaded) {
						seenLoaded = true;
						loadedMicros = rec.timeMicros();
					}
				}
			}
			if (reader.truncation() != null) {
				throw new CutException("Verification failed: truncated output " + clipFile + ": " + reader.truncation());
			}
			if (reader.nextSegment() != null) {
				throw new CutException("Verification failed: unexpected continuation in standalone clip " + clipFile);
			}
		}

		if (records == 0 || !seenLogin || !seenLoaded || !seenChunk) {
			throw new CutException("Verification failed for " + clipFile
				+ " (records=" + records + ", login=" + seenLogin + ", loaded=" + seenLoaded + ", chunk=" + seenChunk + ")");
		}
		if (inBundle) {
			throw new CutException("Verification failed: unbalanced bundle delimiter in " + clipFile);
		}
		if (loadedMicros > result.newClip().startMicros()) {
			throw new CutException("Verification failed: PlayerLoaded (" + loadedMicros
				+ ") is after clip start (" + result.newClip().startMicros() + ") in " + clipFile);
		}
		if (lastTime < result.newClip().endMicros()) {
			throw new CutException("Verification failed: output ends at " + lastTime
				+ " us before clip end " + result.newClip().endMicros() + " us in " + clipFile);
		}
		if (clipRecords == 0) {
			throw new CutException("Verification failed: clip interval has zero packets in " + clipFile);
		}
	}

	private static boolean isAlreadyCutMatching(Path absSource, McrecHeader header, List<RecordingClip> clips, long bytes) {
		if (clips.size() != 1 || !header.json().has("cut") || !header.json().get("cut").isJsonObject()) {
			return false;
		}
		JsonObject cut = header.json().getAsJsonObject("cut");
		if (!cut.has("clipStartMicros") || !cut.has("clipEndMicros")) {
			return false;
		}
		RecordingClip clip = clips.getFirst();
		return cut.get("clipStartMicros").getAsLong() == clip.startMicros()
			&& cut.get("clipEndMicros").getAsLong() == clip.endMicros()
			&& bytes > 0
			&& Files.isRegularFile(absSource);
	}

	private static void validateClipsAgainstHeader(Path source, McrecHeader header, List<RecordingClip> clips) throws CutException {
		long prevEnd = header.segmentStartMicros();
		for (int i = 0; i < clips.size(); i++) {
			RecordingClip clip = clips.get(i);
			if (!clipMatchesHeader(clip, header)) {
				throw new CutException("Clip connection/start does not match recording header (" + source + "): " + clip);
			}
			if (clip.startMicros() < prevEnd) {
				throw new CutException("Clips for " + source + " are overlapping or out of order at index " + i + ": " + clip);
			}
			prevEnd = clip.endMicros();
		}
	}

	static boolean clipMatchesHeader(RecordingClip clip, McrecHeader header) {
		if (clip.connection() == null || clip.startMicros() < header.segmentStartMicros()) {
			return false;
		}
		String connectionId = nonBlankString(header.json(), "connectionId");
		if (connectionId != null) {
			return clip.connection().equals(connectionId);
		}
		String sessionId = nonBlankString(header.json(), "sessionId");
		if (sessionId != null && clip.connection().equals(sessionId)) {
			return true;
		}
		return clip.connection().startsWith("file:");
	}

	private static List<PlannedClip> planClips(Path parentDir, String baseStem, List<RecordingClip> clips, CutConfig config) {
		long preroll = config.prerollMicros();
		long postroll = config.postrollMicros();
		List<PlannedClip> planned = new ArrayList<>(clips.size());
		for (int i = 0; i < clips.size(); i++) {
			RecordingClip clip = clips.get(i);
			String fileName = String.format(java.util.Locale.ROOT, "%s_c%03d_%d-%d.mcrec",
				baseStem, i, clip.startMicros(), clip.endMicros());
			Path finalFile = parentDir.resolve(fileName);
			Path stagedFile = parentDir.resolve("." + fileName + ".cutstage");
			long keepEnd = clip.endMicros() > Long.MAX_VALUE - postroll ? Long.MAX_VALUE : clip.endMicros() + postroll;
			planned.add(new PlannedClip(i, clip, preroll, keepEnd, finalFile, stagedFile));
		}
		return planned;
	}

	/** Flushes a file, or the entries of a directory, so a power loss cannot undo it. */
	private static void forceToDisk(Path path) throws IOException {
		try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ)) {
			channel.force(true);
		}
	}

	static List<Path> deleteSourceFiles(Path absSource, List<Path> originalFiles) throws IOException {
		List<Path> deleted = new ArrayList<>();
		if (Files.isDirectory(absSource)) {
			deleteDirectoryRecursively(absSource);
			deleted.add(absSource);
			return deleted;
		}
		for (Path f : originalFiles) {
			if (Files.deleteIfExists(f)) {
				deleted.add(f);
			}
		}
		return deleted;
	}

	static void deleteDirectoryRecursively(Path dir) throws IOException {
		if (!Files.exists(dir)) {
			return;
		}
		Files.walkFileTree(dir, new SimpleFileVisitor<>() {
			@Override
			public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
				Files.deleteIfExists(file);
				return FileVisitResult.CONTINUE;
			}

			@Override
			public FileVisitResult postVisitDirectory(Path d, IOException exc) throws IOException {
				if (exc != null) {
					throw exc;
				}
				Files.deleteIfExists(d);
				return FileVisitResult.CONTINUE;
			}
		});
	}

	private static void deleteQuietly(Path path) {
		try {
			Files.deleteIfExists(path);
		} catch (IOException ignored) {
		}
	}

	private static @Nullable String nonBlankString(JsonObject json, String key) {
		JsonElement el = json.get(key);
		if (el == null || el.isJsonNull()) {
			return null;
		}
		String value = el.getAsString();
		return value.isBlank() ? null : value;
	}

	private record PlannedClip(int index, RecordingClip clip, long prerollMicros, long keepEndMicros,
							   Path finalFile, Path stagedFile) {
		long keepStartMicros(long loadedMicros) {
			return Math.max(loadedMicros, clip.startMicros() - prerollMicros);
		}
	}

	private static final class ActiveWriter {
		final PlannedClip plan;
		final SegmentWriter writer;
		final RecordingClip newClip;
		final long timeShift;
		final double tps;
		long lastWrittenMicros;
		boolean closed;

		ActiveWriter(PlannedClip plan, SegmentWriter writer, RecordingClip newClip,
					 long timeShift, double tps, long lastWrittenMicros) {
			this.plan = plan;
			this.writer = writer;
			this.newClip = newClip;
			this.timeShift = timeShift;
			this.tps = tps;
			this.lastWrittenMicros = lastWrittenMicros;
		}

		void writeVerbatim(Rec rec) throws IOException {
			long shifted = rec.timeMicros() - timeShift;
			if (shifted < 0) {
				throw new CutException("Shifted timestamp went negative (" + shifted + ") for clip " + plan.clip);
			}
			if (lastWrittenMicros >= 0 && shifted < lastWrittenMicros) {
				throw new CutException("Shifted timestamp regressed (" + shifted + " < " + lastWrittenMicros + ") for clip " + plan.clip);
			}
			writer.write(new Rec(rec.flags(), shifted, rec.data()));
			lastWrittenMicros = shifted;
		}

		/** Keeps the record that decides the clip's last slot switch, past the clip end where it is never replayed. */
		void writeAfterEnd(Rec rec) throws IOException {
			lastWrittenMicros = Math.max(lastWrittenMicros, newClip.endMicros());
			writer.write(new Rec(rec.flags(), lastWrittenMicros, rec.data()));
		}

		CutClipResult finish() throws IOException {
			if (!closed) {
				// If a clip reaches EOF on a format-v2 recording whose final record(s) were skipped FLAG_RAW frames,
				// preserve the recording's end clock with a benign KeepAlive strictly outside [startMicros, endMicros).
				if (lastWrittenMicros < newClip.endMicros()) {
					writer.write(Rec.packet(false, Phase.PLAY, newClip.endMicros(), WireWriter.s2cKeepAlive(0L)));
					lastWrittenMicros = newClip.endMicros();
				}
				closed = true;
				writer.close();
			}
			long size = Files.size(plan.stagedFile);
			return new CutClipResult(plan.clip, newClip, plan.stagedFile, timeShift, tps, size);
		}

		void closeQuietly() {
			if (!closed) {
				closed = true;
				try {
					writer.close();
				} catch (IOException ignored) {
				}
			}
		}
	}
}
