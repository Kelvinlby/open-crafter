package mod.kelvinlby.opencrafter.encoder.quality;

import com.google.gson.Gson;
import mod.kelvinlby.opencrafter.encoder.config.LabelConfig;
import mod.kelvinlby.opencrafter.encoder.format.Phase;
import mod.kelvinlby.opencrafter.encoder.format.Rec;
import mod.kelvinlby.opencrafter.encoder.format.RecordingClip;
import mod.kelvinlby.opencrafter.encoder.quality.GameplayLabels.Evidence;
import mod.kelvinlby.opencrafter.encoder.quality.GameplayLabels.Label;
import mod.kelvinlby.opencrafter.encoder.quality.GameplayLabels.Row;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.GZIPInputStream;

import static java.nio.charset.StandardCharsets.UTF_8;
import static mod.kelvinlby.opencrafter.encoder.quality.Activity.SECOND;
import static org.junit.jupiter.api.Assertions.*;

class GameplayLabelsTest {
	private static Activity moving(int seconds) {
		Activity a = new Activity();
		a.loaded = 100;
		for (int i = 0; i < seconds; i++) {
			Activity.Sample s = new Activity.Sample();
			s.x = i * 4;
			s.path = 4;
			s.positioned = true;
			a.samples.add(s);
		}
		return a;
	}

	private static Rec packet(boolean client, long time, int... bytes) {
		var buf = ByteBuffer.allocate(bytes.length);
		for (int value : bytes) buf.put((byte) value);
		return Rec.packet(client, Phase.PLAY, time, buf.array());
	}

	@Test
	void recordsOnlyDirectedDamageAndAttack() {
		var e = new GameplayEvents();
		e.accept(packet(false, 0, 50, 0, 0, 0, 5));
		e.accept(packet(false, 1, 25, 5, 7, 0)); // environment
		e.accept(packet(false, 2, 25, 5, 7, 6)); // self
		e.accept(packet(false, 3, 25, 7, 7, 9)); // others fighting
		e.accept(packet(false, 4, 25, 5, 7, 9));
		e.accept(packet(false, 5, 25, 128, 1, 7, 6));
		e.accept(packet(true, 6, 46)); // swing
		e.accept(packet(true, 7, 1, 9));
		e.accept(packet(true, 8, 41, 8));
		e.accept(packet(true, 9, 41, 0));
		e.accept(packet(true, 10, 41, 6));
		assertEquals(List.of(4L), e.received);
		assertEquals(List.of(5L), e.dealt);
		assertEquals(List.of(7L, 8L), e.attack);
		assertEquals(List.of(9L), e.digging);
	}

	@Test
	void placementNeedsTimelyMatchingNonAirUpdate() {
		var events = new GameplayEvents();
		for (int i = 0; i < 3; i++) {
			long time = i * SECOND;
			events.accept(packet(true, time, 66, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1));
			events.accept(packet(false, time + 1, 8, 0, 0, 0, 0, 0, 0, 0, 0, 1));
			events.accept(packet(false, time + (i == 1 ? 500_001 : 2), 8, 0, 0, 0, 0, 0, 0, 0, 1, i));
		}
		assertEquals(List.of(new GameplayEvents.Placement(2 * SECOND, 2 * SECOND + 2)), events.placements);
		for (int face = 0; face < 6; face++) {
			long adjacent = GameplayEvents.adjacent(0, face);
			assertNotEquals(0, adjacent);
			assertEquals(0, GameplayEvents.adjacent(adjacent, face ^ 1));
		}
	}

	@Test
	void partitionsMixedClipOnRecordingClockAndHonorsCuts() {
		Activity a = moving(50);
		var e = new GameplayEvents();
		var clip = new RecordingClip("p.mcrec", "c", a.loaded + 5 * SECOND, a.loaded + 45 * SECOND + 10);
		e.attack.add(clip.startMicros() - 1);
		e.placements.add(new GameplayEvents.Placement(clip.startMicros() - 1, clip.startMicros()));
		e.placements.add(new GameplayEvents.Placement(a.loaded + 15 * SECOND, a.loaded + 15 * SECOND + 1));
		e.received.add(a.loaded + 30 * SECOND);
		e.attack.add(clip.endMicros());
		var row = GameplayLabels.classify(clip, a, e);
		assertEquals(List.of(Label.traveling, Label.building, Label.traveling, Label.combat, Label.traveling),
			row.spans().stream().map(GameplayLabels.Span::label).toList());
		assertEquals(clip.endMicros() - clip.startMicros(), row.supportedMicros());
		long time = clip.startMicros();
		for (var span : row.spans()) {
			assertEquals(time, span.startMicros());
			time = span.endMicros();
		}
		assertEquals(clip.endMicros(), time);
		assertEquals(Label.traveling, row.dominant());
	}

	@Test
	void miningAndMenusDoNotCountAsSupportedBuilding() {
		var e = new GameplayEvents();
		var a = moving(10);
		a.samples.forEach(s -> { s.x = s.path = 0; s.kinds = 128 | 32; });
		var clip = new RecordingClip("p.mcrec", "c", a.loaded, a.loaded + 10 * SECOND);
		var menu = GameplayLabels.classify(clip, a, e);
		assertEquals(0, menu.supportedMicros());
		assertEquals(Evidence.noSignal, menu.spans().getFirst().evidence());
		e.digging.addAll(List.of(SECOND, 2 * SECOND));
		var mining = GameplayLabels.classify(clip, a, e);
		assertEquals(0, mining.supportedMicros());
		assertEquals(Evidence.blockWork, mining.spans().getFirst().evidence());
	}

	@Test
	void writesOneSidecarRowPerClipAndRejectsOverlap(@TempDir Path dir) throws Exception {
		var activity = moving(40);
		var result = new PacketScan.Result("a.mcrec", 1, "c", "id", 0, 40 * SECOND, null, activity);
		LabelMain.Reader reader = p -> new LabelMain.Source(result, new GameplayEvents());
		var json = new Gson();
		Path file = dir.resolve("clips.jsonl"), out = dir.resolve("labels");
		String source = dir.resolve("a.mcrec").toString();
		RecordingClip clip = new RecordingClip(source, "c", 100, 10 * SECOND);
		Files.writeString(file, json.toJson(clip) + "\n" + json.toJson(clip));
		assertThrows(IOException.class, () -> LabelMain.publish(file, out, reader));
		assertFalse(Files.exists(out));
		Files.writeString(file, json.toJson(clip));
		LabelMain.publish(file, out, reader);
		try (var in = new GZIPInputStream(Files.newInputStream(out.resolve("labels.jsonl.gz")))) {
			Row row = json.fromJson(new String(in.readAllBytes(), UTF_8), Row.class);
			assertEquals(clip, row.clip());
			assertEquals(Label.traveling, row.dominant());
		}
		assertThrows(IOException.class, () -> LabelMain.publish(file, out, reader));
	}

	@Test
	void smallWindowRadiusDoesNotMisclassifyNonCombatAsCombat() {
		Activity movingActivity = moving(12);
		RecordingClip clip = new RecordingClip("p.mcrec", "c", movingActivity.loaded, movingActivity.loaded + 12 * SECOND);
		GameplayEvents emptyEvents = new GameplayEvents();

		for (int radius : List.of(0, 1)) {
			LabelConfig cfg = new LabelConfig();
			cfg.windowRadiusSeconds = radius;
			Row row = GameplayLabels.classify(clip, movingActivity, emptyEvents, cfg);
			assertEquals(Label.traveling, row.dominant(), "radius=" + radius);
			assertTrue(row.spans().stream().noneMatch(s -> s.label() == Label.combat),
				"Must not label non-combat clip as combat when radius=" + radius);
			assertTrue(row.spans().stream().noneMatch(s -> s.label() == Label.building),
				"Must not label non-building clip as building when radius=" + radius);
		}

		// Still clip with radius 0 and 1 must produce noSignal rather than fight/placement.
		Activity still = moving(6);
		still.samples.forEach(s -> { s.x = 0; s.path = 0; });
		RecordingClip stillClip = new RecordingClip("p.mcrec", "c", still.loaded, still.loaded + 6 * SECOND);
		for (int radius : List.of(0, 1)) {
			LabelConfig cfg = new LabelConfig();
			cfg.windowRadiusSeconds = radius;
			Row row = GameplayLabels.classify(stillClip, still, emptyEvents, cfg);
			assertEquals(0, row.supportedMicros(), "radius=" + radius);
			assertEquals(Evidence.noSignal, row.spans().getFirst().evidence(), "radius=" + radius);
		}
	}
}
