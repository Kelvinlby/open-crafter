package mod.kelvinlby.opencrafter.encoder.cut;

import com.google.gson.Gson;
import mod.kelvinlby.opencrafter.encoder.config.CutConfig;
import mod.kelvinlby.opencrafter.encoder.format.McrecHeader;
import mod.kelvinlby.opencrafter.encoder.format.Phase;
import mod.kelvinlby.opencrafter.encoder.format.Rec;
import mod.kelvinlby.opencrafter.encoder.format.Recording;
import mod.kelvinlby.opencrafter.encoder.format.RecordingClip;
import mod.kelvinlby.opencrafter.encoder.format.RecordingReader;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end tests on real normalized 26.3 sample recordings when present under
 * {@code build/encoder-test-run/normalized/} (copied into a temporary directory so samples are
 * never mutated).
 */
class RealSampleCutTest {
	private static final Gson JSON = new Gson();
	private static final long SEC = 1_000_000L;

	@Test
	void cutsLateClipsFromAllAvailableRealSamplesWithSignificantSavings(@TempDir Path tempDir) throws Exception {
		Path samplesDir = locateSamplesDir();
		Assumptions.assumeTrue(samplesDir != null && Files.isDirectory(samplesDir),
			"Skipping real-sample test: no normalized sample recordings present");

		List<Path> samples;
		try (Stream<Path> s = Files.list(samplesDir)) {
			samples = s.filter(p -> p.getFileName().toString().endsWith(".mcrec")).sorted().toList();
		}
		Assumptions.assumeFalse(samples.isEmpty(), "No .mcrec files in " + samplesDir);

		Path workPackets = Files.createDirectory(tempDir.resolve("packets"));
		List<RecordingClip> clips = new ArrayList<>();
		long totalOriginalBytes = 0;

		for (Path sample : samples) {
			Path copy = workPackets.resolve(sample.getFileName());
			Files.copy(sample, copy);
			totalOriginalBytes += Files.size(copy);

			long loadedMicros = -1;
			long endMicros = 0;
			String connection;
			try (RecordingReader reader = Recording.open(copy).reader()) {
				McrecHeader h = reader.header();
				connection = h.json().has("connectionId") && !h.json().get("connectionId").isJsonNull()
					? h.json().get("connectionId").getAsString()
					: (h.json().has("sessionId") && !h.json().get("sessionId").isJsonNull()
						? h.json().get("sessionId").getAsString()
						: "file:" + copy.getFileName());
				Rec rec;
				while ((rec = reader.next()) != null) {
					if (loadedMicros < 0 && rec.c2s() && rec.phase() == Phase.PLAY && rec.packetId() == Protocol777.C2S_PLAYER_LOADED) {
						loadedMicros = rec.timeMicros();
					}
					endMicros = rec.timeMicros();
				}
			}
			assertTrue(loadedMicros >= 0, "Sample never loaded: " + sample);
			long playable = endMicros - loadedMicros;
			assertTrue(playable > 30 * SEC, "Sample too short: " + sample);

			// Pick a 15-second clip 75% into the recording (forces full leading state compaction + tail truncation!)
			long clipStart = loadedMicros + ((playable * 3 / 4) / SEC) * SEC;
			long clipEnd = Math.min(endMicros - 3 * SEC, clipStart + 15 * SEC);
			clips.add(new RecordingClip(copy.toString(), connection, clipStart, clipEnd));
		}

		Path manifest = tempDir.resolve("clips.jsonl");
		StringBuilder sb = new StringBuilder();
		for (RecordingClip c : clips) {
			sb.append(JSON.toJson(c)).append('\n');
		}
		Files.writeString(manifest, sb.toString(), StandardCharsets.UTF_8);

		CutMain.Summary summary = CutMain.run(new CutMain.Options(manifest, workPackets, null, 2, new CutConfig(), null));
		assertEquals(samples.size(), summary.recordingsCut, "Errors: " + summary.errors);
		assertEquals(0, summary.recordingsFailed, "Errors: " + summary.errors);
		assertEquals(samples.size(), summary.clipsWritten);
		assertEquals(totalOriginalBytes, summary.originalBytes);
		assertTrue(summary.newBytes < totalOriginalBytes / 4,
			"Expected >75% disk savings when cutting late 15s clips from real recordings, got "
				+ summary.newBytes + " vs " + totalOriginalBytes + " (" + summary.savedPercent + "%)");

		// Verify all original copies were deleted and replaced by standalone verified clip files
		for (Path sample : samples) {
			assertFalse(Files.exists(workPackets.resolve(sample.getFileName())));
		}
		List<RecordingClip> updated = Files.readAllLines(manifest).stream()
			.filter(l -> !l.isBlank())
			.map(l -> JSON.fromJson(l, RecordingClip.class))
			.toList();
		assertEquals(clips.size(), updated.size());
		for (int i = 0; i < clips.size(); i++) {
			Path out = Path.of(updated.get(i).source());
			assertTrue(Files.isRegularFile(out));
			assertEquals(clips.get(i).endMicros() - clips.get(i).startMicros(),
				updated.get(i).endMicros() - updated.get(i).startMicros());
		}
	}

	private static Path locateSamplesDir() {
		Path cwd = Path.of("").toAbsolutePath().normalize();
		for (Path dir = cwd; dir != null; dir = dir.getParent()) {
			Path candidate = dir.resolve("build/encoder-test-run/normalized");
			if (Files.isDirectory(candidate)) {
				return candidate;
			}
		}
		return null;
	}
}
