package mod.kelvinlby.opencrafter.encoder.quality;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import mod.kelvinlby.opencrafter.encoder.config.LabelConfig;
import mod.kelvinlby.opencrafter.encoder.format.McrecHeader;
import mod.kelvinlby.opencrafter.encoder.format.Phase;
import mod.kelvinlby.opencrafter.encoder.format.Rec;
import mod.kelvinlby.opencrafter.encoder.format.RecordingClip;
import mod.kelvinlby.opencrafter.encoder.format.SegmentWriter;
import mod.kelvinlby.opencrafter.encoder.quality.GameplayLabels.Evidence;
import mod.kelvinlby.opencrafter.encoder.quality.GameplayLabels.Label;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;

import static mod.kelvinlby.opencrafter.encoder.quality.Activity.SECOND;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LabelConfigTest {
	@Test
	void defaultsAndValidation() {
		LabelConfig cfg = new LabelConfig().validated();
		assertEquals(4, cfg.windowRadiusSeconds);
		assertEquals(5, cfg.contextRadiusSeconds);
		assertTrue(cfg.enableContextFallback);
		assertTrue(cfg.enableClipPriorFallback);
		assertEquals(false, cfg.requireSecondAlignedClips);
		assertEquals(0.5, cfg.movementStepBlocks);
		assertEquals(4.0, cfg.travelNetBlocks);
		assertEquals(12.0, cfg.travelPathBlocks);
		assertEquals(8.0, cfg.digMaxNetBlocks);
		assertEquals(1.0, cfg.slightMotionBlocks);
		assertEquals(500_000L, cfg.placementConfirmMicros);
		assertEquals(-64, cfg.minWorldY);
		assertEquals(320, cfg.maxWorldY);
		assertTrue(cfg.via.enabled);

		LabelConfig bad = new LabelConfig();
		bad.windowRadiusSeconds = -1;
		assertThrows(IllegalArgumentException.class, bad::validated);
	}

	@Test
	void handlesUnalignedClipsUnlessStrictAlignmentRequired() {
		Activity a = new Activity();
		a.loaded = 0;
		for (int i = 0; i < 20; i++) {
			Activity.Sample s = new Activity.Sample();
			s.x = i * 4.0;
			s.path = 4.0;
			s.positioned = true;
			a.samples.add(s);
		}
		RecordingClip unaligned = new RecordingClip("clip.tar", "conn", 500_000L, 10_500_000L);

		// Default requireSecondAlignedClips=false accepts unaligned clips
		var row = GameplayLabels.classify(unaligned, a, new GameplayEvents(), new LabelConfig());
		assertEquals(Label.traveling, row.dominant());
		assertEquals(unaligned.startMicros(), row.spans().getFirst().startMicros());
		assertEquals(unaligned.endMicros(), row.spans().getLast().endMicros());

		// requireSecondAlignedClips=true rejects unaligned clip starts
		LabelConfig strict = new LabelConfig();
		strict.requireSecondAlignedClips = true;
		assertThrows(IllegalArgumentException.class, () -> GameplayLabels.classify(unaligned, a, new GameplayEvents(), strict));
	}

	@Test
	void disablesContextAndClipPriorFallbacksWhenConfigured() {
		Activity a = new Activity();
		a.loaded = 0;
		for (int i = 0; i < 20; i++) {
			Activity.Sample s = new Activity.Sample();
			s.positioned = true;
			a.samples.add(s);
		}
		GameplayEvents events = new GameplayEvents();
		events.attack.add(2 * SECOND);
		RecordingClip clip = new RecordingClip("a.mcrec", "c", 0, 20 * SECOND);

		LabelConfig noFallbacks = new LabelConfig();
		noFallbacks.enableContextFallback = false;
		noFallbacks.enableClipPriorFallback = false;
		var row = GameplayLabels.classify(clip, a, events, noFallbacks);
		assertTrue(row.spans().stream().noneMatch(s -> s.evidence() == Evidence.context));
		assertTrue(row.spans().stream().noneMatch(s -> s.evidence() == Evidence.clipPrior));
		assertTrue(row.spans().stream().anyMatch(s -> s.evidence() == Evidence.noSignal));
	}

	@Test
	void flagCliRunsWithCustomConfigAndViaDisabledRejection(@TempDir Path dir) throws Exception {
		Path nativeRec = dir.resolve("native.mcrec");
		writeNative(nativeRec, 777);
		Path clips = dir.resolve("clips.jsonl");
		RecordingClip clip = new RecordingClip(nativeRec.toAbsolutePath().toString(), "c1", 0, 10 * SECOND);
		Files.writeString(clips, new Gson().toJson(clip) + "\n");

		LabelConfig cfg = new LabelConfig();
		cfg.via.enabled = false;
		Path cfgFile = dir.resolve("label.json");
		Files.writeString(cfgFile, cfg.toJson());

		Path out = dir.resolve("labels-out");
		LabelMain.main(new String[]{
			"--input", clips.toString(),
			"--output", out.toString(),
			"--config", cfgFile.toString()
		});
		assertTrue(Files.isRegularFile(out.resolve("labels.jsonl.gz")));
		assertTrue(Files.isRegularFile(out.resolve("summary.json")));

		// Non-777 recording fails when via.enabled = false
		Path oldRec = dir.resolve("old.mcrec");
		writeNative(oldRec, 767);
		Path oldClips = dir.resolve("old-clips.jsonl");
		Files.writeString(oldClips, new Gson().toJson(new RecordingClip(oldRec.toAbsolutePath().toString(), "c1", 0, 10 * SECOND)) + "\n");
		assertThrows(IOException.class, () -> LabelMain.main(new String[]{
			"--input", oldClips.toString(),
			"--output", dir.resolve("labels-old").toString(),
			"--config", cfgFile.toString()
		}));
	}

	private static void writeNative(Path file, int protocol) throws IOException {
		JsonObject json = new JsonObject();
		json.addProperty("formatVersion", 2);
		json.addProperty("serverProtocolVersion", protocol);
		json.addProperty("recordingId", file.getFileName().toString());
		json.addProperty("connectionId", "c1");
		json.addProperty("bootstrapComplete", true);
		json.addProperty("segmentIndex", 0);
		json.addProperty("segmentStartMicros", 0);
		try (var writer = new SegmentWriter(file, new McrecHeader(json))) {
			writer.write(Rec.packet(false, Phase.PLAY, 0, new byte[]{50, 0, 0, 0, 7}));
			writer.write(Rec.packet(false, Phase.PLAY, 0, new byte[]{46}));
			writer.write(Rec.packet(true, Phase.PLAY, 0, new byte[]{44}));
			for (long t = 0; t < 10 * SECOND; t += 50_000) {
				byte[] pos = ByteBuffer.allocate(34).put((byte) 31).putDouble(t / 1e6 * 4.0).putDouble(64)
					.putDouble(0).putFloat(0).putFloat(0).array();
				writer.write(Rec.packet(true, Phase.PLAY, t, pos));
				writer.write(Rec.packet(true, Phase.PLAY, t, new byte[]{13}));
			}
			writer.write(new Rec(0x29, 10 * SECOND, new byte[]{1}));
		}
	}
}
