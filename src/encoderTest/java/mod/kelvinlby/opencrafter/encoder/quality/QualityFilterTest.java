package mod.kelvinlby.opencrafter.encoder.quality;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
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
import java.util.List;
import java.util.function.BiConsumer;

import static mod.kelvinlby.opencrafter.encoder.quality.Activity.SECOND;
import static org.junit.jupiter.api.Assertions.*;

class QualityFilterTest {
	private static List<Range> minute(BiConsumer<Integer, Sample> simulate) {
		Activity activity = new Activity();
		activity.loaded = 0;
		for (int i = 0; i < 60; i++) {
			Sample s = new Sample();
			s.ticks = 20;
			simulate.accept(i, s);
			activity.samples.add(s);
		}
		return QualityFilter.classify(activity, 60 * SECOND);
	}

	private static void expect(String reason, BiConsumer<Integer, Sample> simulate) {
		assertEquals(List.of(new Range(0, 60 * SECOND, reason)), minute(simulate));
	}

	@Test
	void keepsActivePartsAndCutsOnlyThePause() {
		assertEquals(List.of(new Range(0, 15 * SECOND, "keep"), new Range(15 * SECOND, 45 * SECOND, "idle"),
			new Range(45 * SECOND, 60 * SECOND, "keep")), minute((i, s) -> {
			if (i < 15 || i >= 45) s.turn = 12;
		}));
	}

	@Test
	void distinguishesInactivityFromStationaryPlay() {
		expect("idle", (i, s) -> {});
		expect("keep", (i, s) -> {
			s.actions = i % 6;
			s.kinds = 128;
		});
		expect("keep", (i, s) -> s.turn = i * 2);
		expect("repeated_actions", (i, s) -> {
			s.actions = 20;
			s.kinds = 8;
			s.keys = i % 2;
		});
		expect("action_flood", (i, s) -> s.actions = 60);
		expect("abnormal_tick_rate", (i, s) -> {
			s.ticks = 40;
			s.turn = 25;
		});
	}

	@Test
	void detectsTimedBurstsAndRecurrentRoutes() {
		expect("periodic_bursts", (i, s) -> {
			if (i % 20 == 2) s.turn = 90;
		});
		expect("keep", (i, s) -> {
			if (i == 4 || i == 20 || i == 46) s.turn = 120;
		});
		expect("repeated_path", (i, s) -> {
			s.x = Math.abs(i % 10 - 5);
			s.path = 1;
			s.turn = 15;
		});
		expect("fixed_travel", (i, s) -> {
			s.x = i * 4;
			s.path = 4;
		});
		expect("keep", (i, s) -> {
			s.x = i * 0.5;
			s.path = 0.5;
			s.turn = 3;
		});
	}

	@Test
	void distinguishesSpeedCyclesAndConstantSpinsFromVariedTravel() {
		expect("camera_spin", (i, s) -> {
			s.ticks = 19 + i % 3;
			s.turn = s.ticks * 7;
		});
		expect("speed_cycle", (i, s) -> {
			s.path = 30 + 15 * Math.cos(2 * Math.PI * i / 15);
			s.x = 30 * i;
			s.turn = i % 15 == 0 ? 90 : 0;
		});
		expect("keep", (i, s) -> {
			s.path = 3 + i * 0.2;
			s.x = 3 * i + i * i * 0.1;
			s.turn = i % 11;
		});
	}

	@Test
	void rejectsStationaryFarmingEvenWhenAimAndClickRateVary() {
		Activity activity = new Activity();
		activity.loaded = 0;
		for (int i = 0; i < 180; i++) {
			Sample s = new Sample();
			s.turn = i % 53;
			s.ticks = 20;
			s.actions = (i % 3) * 2;
			s.kinds = s.actions == 0 ? 0 : 9;
			activity.samples.add(s);
		}
		assertEquals(List.of(new Range(0, 180 * SECOND, "repeated_actions")), QualityFilter.classify(activity, 180 * SECOND));
	}

	@Test
	void detectsLongerLoops() {
		Activity activity = new Activity();
		activity.loaded = 0;
		for (int i = 0; i < 180; i++) {
			Sample s = new Sample();
			s.x = Math.abs(i % 50 - 25);
			s.ticks = 20;
			s.turn = 10;
			s.path = 1;
			activity.samples.add(s);
		}
		assertEquals(List.of(new Range(0, 180 * SECOND, "repeated_path")), QualityFilter.classify(activity, 180 * SECOND));
	}

	@Test
	void skipsUnfinishedContinuationsEvenOnACacheHit(@TempDir Path dir) throws Exception {
		Path root = dir.resolve("packets");
		write(root.resolve("player/join.mcrec"), "one", 0, 120 * SECOND);
		String[] args = {root.toString(), dir.resolve("first").toString(), dir.resolve("cache").toString(), "1"};
		QualityMain.main(args);
		Path partial = root.resolve("player/join_s1.mcrec.part");
		Files.writeString(partial, "still downloading");
		args[1] = dir.resolve("second").toString();
		QualityMain.main(args);
		assertEquals(0, Files.size(dir.resolve("second/clips.jsonl")));
		assertEquals("still downloading", Files.readString(partial));
	}

	@Test
	void wrapsYawAndEndsAtDeath() {
		Activity a = new Activity();
		a.accept(Rec.packet(true, Phase.PLAY, 0, new byte[]{44}));
		for (int i = 0; i < 10; i++) {
			byte[] rot = ByteBuffer.allocate(10).put((byte) 32).putFloat(i % 2 == 0 ? 179 : -179).putFloat(0).array();
			a.accept(Rec.packet(true, Phase.PLAY, i * SECOND, rot));
			a.accept(Rec.packet(true, Phase.PLAY, i * SECOND, new byte[]{13}));
		}
		a.accept(Rec.packet(false, Phase.PLAY, 10 * SECOND, new byte[]{69}));
		assertEquals(2, a.samples.get(1).turn);
		assertEquals(List.of(new Range(0, 10 * SECOND, "keep"), new Range(10 * SECOND, 15 * SECOND, "death_screen")),
			QualityFilter.classify(a, 15 * SECOND));
	}

	@Test
	void usesWholeConnectionClockAndKeepsTwoMinutesExactly(@TempDir Path dir) throws Exception {
		Path root = dir.resolve("packets"), out = dir.resolve("selection");
		write(root.resolve("player/join.mcrec"), "one", 0, 80 * SECOND);
		write(root.resolve("player/respawn.mcrec"), "one", 80 * SECOND, 120 * SECOND);
		write(root.resolve("player/brief.mcrec"), "two", 0, 120 * SECOND - 1);
		Files.writeString(root.resolve("player/open.mcrec.part"), "open");
		Files.writeString(root.resolve("player/damaged.mcrec"), "bad");
		String[] args = {root.toString(), out.toString(), dir.resolve("cache").toString(), "2"};
		QualityMain.main(args);
		assertTrue(Files.isSymbolicLink(out.resolve("whole/player/join.mcrec")));
		assertTrue(Files.isSymbolicLink(out.resolve("whole/player/respawn.mcrec")));
		assertFalse(Files.exists(out.resolve("whole/player/brief.mcrec")));
		assertEquals(2, Files.readAllLines(out.resolve("clips.jsonl")).size());
		assertEquals(4, Files.readAllLines(out.resolve("audit.jsonl")).size());
		var summary = JsonParser.parseString(Files.readString(out.resolve("summary.json"))).getAsJsonObject();
		assertEquals(120 * SECOND, summary.get("keptMicros").getAsLong());
		assertEquals(1, summary.get("shortSessions").getAsInt());
		assertThrows(IOException.class, () -> QualityMain.main(args));
		args[1] = dir.resolve("rerun").toString();
		QualityMain.main(args);
		assertEquals(-1, Files.mismatch(out.resolve("clips.jsonl"), dir.resolve("rerun/clips.jsonl")));
	}

	private static void write(Path file, String connection, long start, long end) throws IOException {
		JsonObject json = new JsonObject();
		json.addProperty("formatVersion", 2);
		json.addProperty("serverProtocolVersion", 777);
		json.addProperty("recordingId", file.getFileName().toString());
		json.addProperty("connectionId", connection);
		json.addProperty("bootstrapComplete", true);
		json.addProperty("segmentStartMicros", start);
		try (var writer = new SegmentWriter(file, new McrecHeader(json))) {
			writer.write(Rec.packet(false, Phase.PLAY, 0, new byte[]{50}));
			writer.write(Rec.packet(false, Phase.PLAY, start, new byte[]{46}));
			writer.write(Rec.packet(true, Phase.PLAY, start, new byte[]{44}));
			for (long time = start; time < end; time += 50_000) {
				byte[] pos = ByteBuffer.allocate(34).put((byte) 31).putDouble(time / 1e6).putDouble(0)
					.putDouble(0).putFloat(time / 1e5f).putFloat(0).array();
				writer.write(Rec.packet(true, Phase.PLAY, time, pos));
				writer.write(Rec.packet(true, Phase.PLAY, time, new byte[]{13}));
			}
			writer.write(new Rec(0x29, end, new byte[]{1}));
		}
	}
}
