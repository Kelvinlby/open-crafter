package mod.kelvinlby.opencrafter.encoder.quality;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import mod.kelvinlby.opencrafter.encoder.config.QualityConfig;
import mod.kelvinlby.opencrafter.encoder.format.McrecHeader;
import mod.kelvinlby.opencrafter.encoder.format.Phase;
import mod.kelvinlby.opencrafter.encoder.format.Rec;
import mod.kelvinlby.opencrafter.encoder.format.SegmentWriter;
import mod.kelvinlby.opencrafter.encoder.quality.Activity.Sample;
import mod.kelvinlby.opencrafter.encoder.quality.QualityFilter.Range;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.function.BiConsumer;

import static mod.kelvinlby.opencrafter.encoder.quality.Activity.SECOND;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class QualityConfigAndCacheTest {
	private static Activity buildActivity(int seconds, BiConsumer<Integer, Sample> simulate) {
		Activity activity = new Activity();
		activity.loaded = 0;
		for (int i = 0; i < seconds; i++) {
			Sample s = new Sample();
			s.ticks = 20;
			simulate.accept(i, s);
			activity.samples.add(s);
		}
		return activity;
	}

	@Test
	void defaultsAndValidation() {
		QualityConfig cfg = new QualityConfig().validated();
		assertEquals(120, cfg.minSessionSeconds);
		assertEquals(30, cfg.idleCutSeconds);
		assertEquals(5, cfg.minClipSeconds);
		assertEquals(60, cfg.windowSeconds);
		assertEquals(5, cfg.windowStepSeconds);
		assertEquals(180, cfg.routeWindowSeconds);
		assertEquals(0.08, cfg.quietPathBlocks);
		assertEquals(1.0, cfg.quietTurnDegrees);
		assertTrue(cfg.strictMetadata);
		assertTrue(cfg.via.enabled);

		QualityConfig bad = new QualityConfig();
		bad.windowSeconds = 0;
		assertThrows(IllegalArgumentException.class, bad::validated);

		QualityConfig badRatio = new QualityConfig();
		badRatio.loopMatchRatio = 1.5;
		assertThrows(IllegalArgumentException.class, badRatio::validated);
	}

	@Test
	void ruleTogglesDisableSpecificFilters() {
		Activity idleActivity = buildActivity(60, (i, s) -> {});
		QualityConfig noIdle = new QualityConfig();
		noIdle.checkIdle = false;
		assertEquals(List.of(new Range(0, 60 * SECOND, "keep")), QualityFilter.classify(idleActivity, 60 * SECOND, noIdle));

		Activity floodActivity = buildActivity(60, (i, s) -> {
			s.actions = 60;
			s.turn = 10 + (i % 7);
		});
		QualityConfig noFlood = new QualityConfig();
		noFlood.checkActionFlood = false;
		noFlood.checkRegularActions = false;
		assertEquals(List.of(new Range(0, 60 * SECOND, "keep")), QualityFilter.classify(floodActivity, 60 * SECOND, noFlood));

		Activity spinActivity = buildActivity(60, (i, s) -> {
			s.ticks = 20;
			s.turn = 140.0;
		});
		QualityConfig noSpin = new QualityConfig();
		noSpin.checkSpin = false;
		assertEquals(List.of(new Range(0, 60 * SECOND, "keep")), QualityFilter.classify(spinActivity, 60 * SECOND, noSpin));

		Activity badTicks = buildActivity(60, (i, s) -> {
			s.ticks = 40;
			s.turn = 25;
		});
		QualityConfig noTickCheck = new QualityConfig();
		noTickCheck.checkTickRate = false;
		assertEquals(List.of(new Range(0, 60 * SECOND, "keep")), QualityFilter.classify(badTicks, 60 * SECOND, noTickCheck));
	}

	@Test
	void cacheIsReusedAcrossQualityConfigThresholdChanges(@TempDir Path dir) throws Exception {
		Path root = dir.resolve("packets");
		Path cache = dir.resolve("cache");
		Path file = root.resolve("player/walk.mcrec");
		writeRecording(file, true, 777, "conn-1", 0, 120 * SECOND, 0.25);

		// First run with default quietPathBlocks=0.08 keeps all 120s.
		Path out1 = dir.resolve("out1");
		QualityMain.run(root, out1, cache, 1, new QualityConfig());
		Path cachedFile = cache.resolve("player/walk.mcrec.json.gz");
		assertTrue(Files.isRegularFile(cachedFile));
		FileTime firstCacheTime = Files.getLastModifiedTime(cachedFile);
		assertEquals(1, Files.readAllLines(out1.resolve("clips.jsonl")).size());

		// Second run with stricter quietPathBlocks=100.0 & high quietTurnDegrees=999 marks everything idle
		// while reusing the exact same cached .json.gz telemetry!
		QualityConfig strict = new QualityConfig();
		strict.quietPathBlocks = 100.0;
		strict.quietTurnDegrees = 999.0;
		Path cfgFile = dir.resolve("strict.json");
		Files.writeString(cfgFile, strict.toJson());

		Path out2 = dir.resolve("out2");
		QualityMain.main(new String[]{
			"--input", root.toString(),
			"--output", out2.toString(),
			"--cache", cache.toString(),
			"--workers", "1",
			"--config", cfgFile.toString()
		});
		assertEquals(firstCacheTime, Files.getLastModifiedTime(cachedFile), "Expected scan cache reuse across threshold changes");
		assertEquals(0, Files.size(out2.resolve("clips.jsonl")));
	}

	@Test
	void nonStrictMetadataFallsBackGracefullyOnMinimalHeaders(@TempDir Path dir) throws Exception {
		Path root = dir.resolve("packets");
		Path sessionDir = root.resolve("session-a");
		Files.createDirectories(sessionDir);
		writeRecording(sessionDir.resolve("0000.mcrec"), false, 777, null, 0, 60 * SECOND, 1.0);
		Files.writeString(sessionDir.resolve("session.json"), "{\"segments\":[{\"file\":\"0000.mcrec\"}]}");

		// Strict mode rejects missing metadata
		QualityConfig strictCfg = new QualityConfig();
		strictCfg.minSessionSeconds = 30;
		Path outStrict = dir.resolve("out-strict");
		QualityMain.run(root, outStrict, dir.resolve("cache-strict"), 1, strictCfg);
		assertEquals(0, Files.size(outStrict.resolve("clips.jsonl")));

		// Non-strict mode synthesizes connectionId/recordingId and links session directory
		QualityConfig relaxedCfg = new QualityConfig();
		relaxedCfg.strictMetadata = false;
		relaxedCfg.minSessionSeconds = 30;
		Path outRelaxed = dir.resolve("out-relaxed");
		QualityMain.run(root, outRelaxed, dir.resolve("cache-relaxed"), 1, relaxedCfg);
		assertEquals(1, Files.readAllLines(outRelaxed.resolve("clips.jsonl")).size());
		assertTrue(Files.isSymbolicLink(outRelaxed.resolve("whole/session-a")));
		JsonObject summary = JsonParser.parseString(Files.readString(outRelaxed.resolve("summary.json"))).getAsJsonObject();
		assertEquals(1, summary.get("retainedPlayers").getAsInt());
	}

	@Test
	void viaDisabledRejectsNonNativeProtocolCleanly(@TempDir Path dir) throws Exception {
		Path root = dir.resolve("packets");
		writeRecording(root.resolve("player/old.mcrec"), true, 767, "old-conn", 0, 120 * SECOND, 1.0);
		QualityConfig cfg = new QualityConfig();
		cfg.via.enabled = false;
		Path out = dir.resolve("out-novia");
		QualityMain.run(root, out, dir.resolve("cache-novia"), 1, cfg);
		assertEquals(0, Files.size(out.resolve("clips.jsonl")));
		String audit = Files.readString(out.resolve("audit.jsonl"));
		assertTrue(audit.contains("unsupported_protocol"), audit);
	}

	@Test
	void singleFileInputWorksForQualityMain(@TempDir Path dir) throws Exception {
		Path single = dir.resolve("walk.mcrec");
		writeRecording(single, true, 777, "conn-single", 0, 120 * SECOND, 0.5);

		Path out = dir.resolve("out-single");
		Path cache = dir.resolve("cache-single");
		QualityMain.run(single, out, cache, 1, new QualityConfig());

		assertTrue(Files.isRegularFile(cache.resolve("walk.mcrec.json.gz")), "Cache must be keyed by filename, not empty path");
		assertFalse(Files.exists(cache.resolve(".json.gz")));
		assertEquals(1, Files.readAllLines(out.resolve("clips.jsonl")).size());
		Path wholeLink = out.resolve("whole/walk.mcrec");
		assertTrue(Files.isSymbolicLink(wholeLink), "whole/walk.mcrec symlink must be placed inside whole/");
		assertEquals(single.toRealPath(), wholeLink.toRealPath());

		JsonObject audit = JsonParser.parseString(Files.readString(out.resolve("audit.jsonl")).trim()).getAsJsonObject();
		assertEquals("walk.mcrec", audit.get("file").getAsString());
	}

	@Test
	void nonStrictNestedDirectoryRoundTripsFromQualityMainToLabelMain(@TempDir Path dir) throws Exception {
		Path root = dir.resolve("packets");
		Path nested = root.resolve("playerA/sub/walk.mcrec");
		writeRecording(nested, false, 777, null, 0, 60 * SECOND, 1.0);

		QualityConfig relaxed = new QualityConfig();
		relaxed.strictMetadata = false;
		relaxed.minSessionSeconds = 30;
		Path qualityOut = dir.resolve("quality-out");
		QualityMain.run(root, qualityOut, dir.resolve("quality-cache"), 1, relaxed);

		List<String> clipLines = Files.readAllLines(qualityOut.resolve("clips.jsonl"));
		assertEquals(1, clipLines.size());
		JsonObject clipJson = JsonParser.parseString(clipLines.getFirst()).getAsJsonObject();
		assertEquals("file:playerA/sub/walk.mcrec", clipJson.get("connection").getAsString().replace('\\', '/'));

		Path labelsOut = dir.resolve("labels-out");
		LabelMain.main(new String[]{
			"--input", qualityOut.resolve("clips.jsonl").toString(),
			"--output", labelsOut.toString()
		});
		assertTrue(Files.isRegularFile(labelsOut.resolve("labels.jsonl.gz")));
		assertTrue(Files.isRegularFile(labelsOut.resolve("summary.json")));

		// Verify mismatched synthetic basenames and null connections are still rejected.
		assertFalse(LabelMain.connectionMatches(null, "file:walk.mcrec"));
		assertFalse(LabelMain.connectionMatches("file:playerA/other.mcrec", "file:walk.mcrec"));
		assertFalse(LabelMain.connectionMatches("file:playerA/notwalk.mcrec", "file:walk.mcrec"));
		assertFalse(LabelMain.connectionMatches("file:playerA/walk.mcrec", "conn-explicit"));
	}

	private static void writeRecording(Path file, boolean fullMetadata, int protocol, String connection,
									   long start, long end, double stepPerSec) throws IOException {
		JsonObject json = new JsonObject();
		json.addProperty("formatVersion", 2);
		json.addProperty("serverProtocolVersion", protocol);
		json.addProperty("segmentStartMicros", start);
		if (fullMetadata) {
			json.addProperty("recordingId", file.getFileName().toString());
			json.addProperty("connectionId", connection);
			json.addProperty("bootstrapComplete", true);
			json.addProperty("segmentIndex", 0);
		} else {
			json.addProperty("playerName", "Alex");
		}
		try (var writer = new SegmentWriter(file, new McrecHeader(json))) {
			writer.write(Rec.packet(false, Phase.PLAY, 0, new byte[]{50, 0, 0, 0, 1}));
			writer.write(Rec.packet(false, Phase.PLAY, start, new byte[]{46}));
			writer.write(Rec.packet(true, Phase.PLAY, start, new byte[]{44}));
			for (long time = start; time < end; time += 50_000) {
				double x = (time / 1e6) * stepPerSec;
				byte[] pos = ByteBuffer.allocate(34).put((byte) 31).putDouble(x).putDouble(64)
					.putDouble(0).putFloat((float) ((time / 1e6) * 7.0)).putFloat(0).array();
				writer.write(Rec.packet(true, Phase.PLAY, time, pos));
				writer.write(Rec.packet(true, Phase.PLAY, time, new byte[]{13}));
			}
			writer.write(new Rec(0x29, end, new byte[]{1}));
		}
	}
}
