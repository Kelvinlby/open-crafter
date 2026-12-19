package mod.kelvinlby.opencrafter.encoder.format;

import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.zip.CRC32;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SegmentRecoveryTest {
	@TempDir Path dir;
	private static final byte[] MIXED = {0x29, 0, 1, 13, 9, 12, 1, 13, 0x29, 1, 1, 7};
	private static final byte[] SINGLE = {8, 0, 1, 42};

	@Test
	void allCodecsHandleShrinkingBlocksAndTornTails() throws IOException {
		for (BlockCodec codec : BlockCodec.values()) {
			Path path = dir.resolve(codec + ".mcrec.part");
			try (DataOutputStream out = open(path, codec)) {
				block(out, codec, MIXED, 500, false);
				block(out, codec, SINGLE, 600, false);
				out.writeByte(0xb1);
				out.writeInt(123);
			}
			try (RecordingReader reader = Recording.open(path).reader()) {
				Rec first = reader.next();
				assertEquals(512, first.timeMicros());
				Rec second = reader.next();
				assertEquals(600, second.timeMicros());
				assertEquals(42, second.packetId());
				assertEquals(13, first.packetId(), "payload survives scratch buffer reuse");
				assertNull(reader.next());
				assertTrue(reader.warnings().getFirst().contains("torn block header"));
			}
		}
	}

	@Test
	void recoversBeforeDamagedCompressedDataOrBadChecksum() throws IOException {
		for (BlockCodec codec : BlockCodec.values()) {
			Path path = dir.resolve(codec + ".mcrec");
			try (DataOutputStream out = open(path, codec)) {
				block(out, codec, SINGLE, 20, false);
				block(out, codec, MIXED, 30, true);
			}
			try (RecordingReader reader = Recording.open(path).reader()) {
				assertEquals(20, reader.next().timeMicros());
				assertNull(reader.next());
				assertEquals(1, reader.warnings().size());
			}
		}
	}

	@Test
	void missingContinuationIsReported() throws IOException {
		Path path = dir.resolve("split.mcrec");
		try (DataOutputStream out = open(path, BlockCodec.NONE)) {
			block(out, BlockCodec.NONE, SINGLE, 20, false);
			out.writeByte(McrecFormat.TRAILER_MARKER);
			out.writeInt(1);
			out.writeLong(1);
			out.writeLong(20);
			String next = "split_s1.mcrec";
			out.writeInt(next.length());
			out.writeBytes(next);
			out.write(McrecFormat.TRAILER_TEXT);
		}
		try (RecordingReader reader = Recording.open(path).reader()) {
			assertEquals(20, reader.next().timeMicros());
			assertNull(reader.next());
			assertTrue(reader.warnings().getFirst().contains("missing continuation split_s1.mcrec"));
		}
	}

	@Test
	void rawRecordMustStillFitItsBlock() throws IOException {
		Path path = dir.resolve("bad.mcrec");
		try (DataOutputStream out = open(path, BlockCodec.NONE)) {
			block(out, BlockCodec.NONE, new byte[]{0x29, 0, 4, 9}, 0, false);
		}
		try (RecordingReader reader = Recording.open(path).reader()) {
			assertThrows(IOException.class, reader::next);
		}
	}

	@Test
	void durationUsesTheCutTimeAndLastContinuationTrailer() throws IOException {
		JsonObject json = new JsonObject();
		json.addProperty("segmentStartMicros", 3_600_000_000L);
		McrecHeader header = new McrecHeader(json);
		Path path = dir.resolve("cut.mcrec");
		try (SegmentWriter writer = new SegmentWriter(path, header)) {
			writer.write(Rec.packet(false, Phase.CONFIGURATION, 0, new byte[]{1}));
			writer.write(Rec.packet(false, Phase.PLAY, header.segmentStartMicros(), new byte[]{2}));
		}
		Path last = dir.resolve("cut_s1.mcrec.part");
		try (SegmentWriter writer = new SegmentWriter(last, header)) {
			writer.write(Rec.packet(false, Phase.PLAY, 3_610_000_000L, new byte[]{3}));
		}
		Recording recording = Recording.open(path);
		assertEquals(10_000, recording.durationMillis(header).orElseThrow());
		Files.write(last, Arrays.copyOf(Files.readAllBytes(last), (int) Files.size(last) - 1));
		assertTrue(recording.durationMillis(header).isEmpty());
	}

	private static DataOutputStream open(Path path, BlockCodec codec) throws IOException {
		JsonObject json = new JsonObject();
		json.addProperty("formatVersion", 2);
		json.addProperty("codecId", codec.id);
		byte[] header = new McrecHeader(json).toBytes();
		DataOutputStream out = new DataOutputStream(Files.newOutputStream(path));
		out.write(McrecFormat.MAGIC);
		out.writeInt(header.length);
		out.write(header);
		return out;
	}

	private static void block(DataOutputStream out, BlockCodec codec, byte[] bytes, long start, boolean corrupt) throws IOException {
		CRC32 crc = new CRC32();
		crc.update(bytes);
		byte[] compressed = codec.compress(bytes, bytes.length, 3);
		if (corrupt) {
			compressed[0] ^= 1;
		}
		out.writeByte(0xb1);
		out.writeInt(bytes.length);
		out.writeInt(compressed.length);
		out.writeInt((int) crc.getValue());
		out.writeLong(start);
		out.write(compressed);
	}
}
