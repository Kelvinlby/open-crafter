package mod.kelvinlby.opencrafter.encoder.client;

import com.google.gson.JsonObject;
import mod.kelvinlby.opencrafter.encoder.format.McrecHeader;
import mod.kelvinlby.opencrafter.encoder.format.Phase;
import mod.kelvinlby.opencrafter.encoder.format.Rec;
import mod.kelvinlby.opencrafter.encoder.format.Recording;
import mod.kelvinlby.opencrafter.encoder.format.SegmentWriter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RecordFeedTest {
	@TempDir Path dir;

	@Test
	void rawLoadAndTickMarkersDoNotAffectReplay() throws IOException {
		try (RecordFeed feed = feed(new Rec(0x29, 1, new byte[]{44}), server(2), client(3, 44),
			new Rec(0x29, 4, new byte[]{13}), client(5, 7), client(6, 13), server(7))) {
			List<Rec> received = new ArrayList<>();
			feed.load(received::add, received::size);
			assertEquals(3, feed.loadedMicros());
			assertEquals(1, received.size());
			feed.readAhead(3);
			assertEquals(List.of(), feed.takeTicksUntil(5));
			List<TickGroup> ticks = feed.takeTicksUntil(6);
			assertEquals(1, ticks.size());
			assertEquals(List.of(7, 13), ticks.getFirst().records().stream().map(Rec::packetId).toList());
			feed.deliverS2C(16, received::add);
			assertEquals(1, received.size());
			feed.deliverS2C(17, received::add);
			assertEquals(2, received.size());
			assertTrue(feed.exhausted());
		}
	}

	@Test
	void earlyLoadMarkerWaitsForTerrainAcrossAClockJump() throws IOException {
		try (RecordFeed feed = feed(server(1), client(3_600_000_000L, 44), server(3_600_200_000L),
			client(3_601_500_000L, 13))) {
			List<Rec> received = new ArrayList<>();
			feed.load(received::add, () -> received.size() - 1);
			assertEquals(3_600_200_000L, feed.loadedMicros());
			assertEquals(2, received.size());
		}
	}

	@Test
	void keepsInputsDuringTerrainLoadAndFlushesUnterminatedTicks() throws IOException {
		try (RecordFeed feed = feed(client(1, 44), client(2, 7), client(3, 13), server(4),
			client(5, 8), client(500_000, 9))) {
			List<Rec> received = new ArrayList<>();
			feed.load(received::add, received::size);
			feed.readAhead(feed.loadedMicros());
			List<TickGroup> ticks = feed.takeTicksUntil(Long.MAX_VALUE);
			assertEquals(List.of(7, 8, 9), ticks.stream().map(t -> t.records().getFirst().packetId()).toList());
			assertTrue(feed.exhausted());
		}
	}

	@Test
	void missingLoadMarkerAndMissingTerrainAreReported() throws IOException {
		try (RecordFeed feed = feed(server(1), new Rec(0x29, 2, new byte[]{44}))) {
			assertThrows(IOException.class, () -> feed.load(r -> {}, () -> 1));
		}
		try (RecordFeed feed = feed(client(1, 44))) {
			assertThrows(IOException.class, () -> feed.load(r -> {}, () -> 0));
		}
	}

	private Rec server(long time) {
		return Rec.packet(false, Phase.PLAY, time, new byte[]{1});
	}

	private Rec client(long time, int id) {
		return Rec.packet(true, Phase.PLAY, time, new byte[]{(byte) id});
	}

	private RecordFeed feed(Rec... records) throws IOException {
		Path file = dir.resolve("feed.mcrec");
		JsonObject header = new JsonObject();
		header.addProperty("formatVersion", 2);
		try (SegmentWriter writer = new SegmentWriter(file, new McrecHeader(header))) {
			for (Rec record : records) {
				writer.write(record);
			}
		}
		return new RecordFeed(Recording.open(file).reader(), 13, 44, 10);
	}
}
