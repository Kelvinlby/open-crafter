package mod.kelvinlby.opencrafter.encoder.cut;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import mod.kelvinlby.opencrafter.encoder.config.CutConfig;
import mod.kelvinlby.opencrafter.encoder.format.McrecFormat;
import mod.kelvinlby.opencrafter.encoder.format.McrecHeader;
import mod.kelvinlby.opencrafter.encoder.format.Phase;
import mod.kelvinlby.opencrafter.encoder.format.Rec;
import mod.kelvinlby.opencrafter.encoder.format.Recording;
import mod.kelvinlby.opencrafter.encoder.format.RecordingClip;
import mod.kelvinlby.opencrafter.encoder.format.RecordingReader;
import mod.kelvinlby.opencrafter.encoder.format.SegmentWriter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ClipCutterTest {
	private static final Gson JSON = new Gson();
	private static final long SEC = 1_000_000L;

	@Test
	void eliminatesDeadChunksAndEntitiesCoalescesSurvivingStateAndCraftsTpsTimemarks(@TempDir Path tempDir) throws Exception {
		Path packetsDir = Files.createDirectory(tempDir.resolve("packets"));
		Path recFile = packetsDir.resolve("session.mcrec");

		List<Rec> records = new ArrayList<>();
		// Configuration + Login
		records.add(Rec.packet(false, Phase.CONFIGURATION, 0, new byte[]{1, 2, 3}));
		records.add(Rec.packet(false, Phase.PLAY, 10_000, loginPacket(100)));
		records.add(Rec.packet(false, Phase.PLAY, 20_000, chunkCacheRadius(10)));
		records.add(Rec.packet(false, Phase.PLAY, 25_000, chunkCacheCenter(0, 0)));
		// Initial 20 chunks loaded (0..19) with 8 KiB payloads each
		for (int cx = 0; cx < 20; cx++) {
			records.add(Rec.packet(false, Phase.PLAY, 30_000 + cx * 1000L, chunkPacket(cx, 0, 8192)));
		}
		records.add(Rec.packet(true, Phase.PLAY, 1_000_000, WireWriter.c2sPlayerLoaded()));

		// Non-clip region [1s .. 100s]:
		// - Custom TPS = 10 TPS (100 ms/tick) starting at t = 2s
		records.add(Rec.packet(false, Phase.PLAY, 2 * SEC, tickingState(10.0F, false)));
		// - Forget chunks 0..14 (15 dead chunks!) and send block updates to dead chunk 0 + live chunk 18
		records.add(Rec.packet(false, Phase.PLAY, 5 * SEC, blockUpdate(5, 64, 5, 99)));   // chunk (0,0) -> dead!
		records.add(Rec.packet(false, Phase.PLAY, 6 * SEC, blockUpdate(18 * 16 + 3, 64, 3, 42))); // chunk (18,0) -> live!
		for (int cx = 0; cx < 15; cx++) {
			records.add(Rec.packet(false, Phase.PLAY, 10 * SEC + cx * 1000L, forgetChunk(cx, 0)));
		}
		// - Move chunk cache center to (17, 0)
		records.add(Rec.packet(false, Phase.PLAY, 15 * SEC, chunkCacheCenter(17, 0)));
		// - Spawn 10 entities (201..210), move all, remove 201..208 (8 dead!), keep 209 & 210 alive
		for (int eid = 201; eid <= 210; eid++) {
			records.add(Rec.packet(false, Phase.PLAY, 20 * SEC + eid * 100L, addEntity(eid, 10.0, 64.0, 10.0)));
			for (int step = 0; step < 20; step++) {
				records.add(Rec.packet(false, Phase.PLAY, 21 * SEC + step * 100_000L + eid,
					moveEntityPos(eid, (short) 4096, (short) 0, (short) 0, true))); // +1 block X per step -> +20 X
			}
			records.add(Rec.packet(false, Phase.PLAY, 30 * SEC + eid, WireWriter.s2cRotateHead(eid, (byte) 64)));
		}
		records.add(Rec.packet(false, Phase.PLAY, 35 * SEC, removeEntities(201, 202, 203, 204, 205, 206, 207, 208)));

		// - Mob effects on local player 100 at t = 50s (at 10 TPS, 48s until keepStart=98s = 480 ticks!):
		//   Effect 1: duration 200 ticks -> expires before 98s (MUST BE DROPPED!)
		//   Effect 2: duration 1000 ticks -> 520 ticks left at 98s!
		//   Effect 3: duration -1 (infinite) -> stays -1!
		records.add(Rec.packet(false, Phase.PLAY, 50 * SEC, WireWriter.s2cUpdateMobEffect(100, 1, 0, 200, (byte) 7)));
		records.add(Rec.packet(false, Phase.PLAY, 50 * SEC, WireWriter.s2cUpdateMobEffect(100, 2, 1, 1000, (byte) 7)));
		records.add(Rec.packet(false, Phase.PLAY, 50 * SEC, WireWriter.s2cUpdateMobEffect(100, 3, 0, -1, (byte) 7)));

		// - Cooldown at t = 50s: 600 ticks at 10 TPS -> 120 ticks left at 98s!
		records.add(Rec.packet(false, Phase.PLAY, 50 * SEC, WireWriter.s2cCooldown("minecraft:ender_pearl", 600)));

		// - Transient spam (chat / particles / tab list) in non-clip region
		for (int i = 0; i < 200; i++) {
			records.add(Rec.packet(false, Phase.PLAY, 60 * SEC + i * 10_000L, tabListPacket(1024)));
			records.add(Rec.packet(false, Phase.PLAY, 60 * SEC + i * 10_000L + 1, dummyPacket(Protocol777.S2C_LEVEL_PARTICLES, 512)));
		}
		// - Local player walks to (280, 64, 5) before clip
		records.add(Rec.packet(true, Phase.PLAY, 90 * SEC, WireWriter.c2sMovePlayerPosRot(280.0, 64.0, 5.0, 45.0F, -10.0F, true, false)));
		records.add(Rec.packet(true, Phase.PLAY, 90 * SEC, WireWriter.c2sSetCarriedItem(4)));
		records.add(Rec.packet(true, Phase.PLAY, 90 * SEC, WireWriter.c2sClientTickEnd()));

		// Clip region [100s .. 110s] + preroll [98s .. 100s] + postroll [110s .. 112s]
		for (long t = 98 * SEC; t <= 115 * SEC; t += 100_000L) { // 10 TPS
			records.add(Rec.packet(true, Phase.PLAY, t, WireWriter.c2sMovePlayerPosRot(280.0 + (t - 98 * SEC) / 1e6, 64.0, 5.0, 45.0F, -10.0F, true, false)));
			records.add(Rec.packet(true, Phase.PLAY, t, WireWriter.c2sClientTickEnd()));
		}
		// Tail bloat [115s .. 150s] that must be completely truncated!
		for (int cx = 50; cx < 80; cx++) {
			records.add(Rec.packet(false, Phase.PLAY, 120 * SEC + cx * 1000L, chunkPacket(cx, 0, 8192)));
		}

		writeRecording(recFile, "conn-1", "rec-1", 0, records);
		long origBytes = Files.size(recFile);

		CutConfig cfg = new CutConfig();
		cfg.prerollSeconds = 2.0;
		cfg.postrollSeconds = 2.0;
		RecordingClip clip = new RecordingClip(recFile.toString(), "conn-1", 100 * SEC, 110 * SEC);

		ClipCutter.RecordingCutResult result = ClipCutter.cutRecordingInPlace(recFile, List.of(clip), cfg, tempDir.resolve("via"));

		// Original deleted, standalone clip exists and is dramatically smaller!
		assertFalse(Files.exists(recFile));
		assertEquals(1, result.clips().size());
		Path outFile = result.clips().getFirst().outputFile();
		assertTrue(Files.isRegularFile(outFile));
		assertTrue(result.newBytes() < origBytes / 3, "Expected >3x savings, got " + result.newBytes() + " vs " + origBytes);

		// Inspect cut clip contents
		Set<Long> liveChunksSeen = new HashSet<>();
		Set<Integer> entitiesAdded = new HashSet<>();
		Map<Integer, WireReader.Vec3d> entityTeleportedPos = new HashMap<>();
		Map<Integer, Integer> mobEffectDurations = new HashMap<>();
		int cooldownDuration = -1;
		int tabListCount = 0;
		int particleCount = 0;
		int chunkCenterIndex = -1;
		int firstChunkIndex = -1;
		long loadedTime = -1;

		try (RecordingReader reader = Recording.open(outFile).reader()) {
			McrecHeader hdr = reader.header();
			assertTrue(hdr.json().has("cut"));
			assertEquals(10.0, hdr.json().getAsJsonObject("cut").get("tps").getAsDouble(), 1e-6);

			Rec rec;
			int idx = 0;
			while ((rec = reader.next()) != null) {
				if (rec.phase() == Phase.PLAY && !rec.c2s()) {
					WireReader wr = new WireReader(rec.data());
					int pid = wr.readVarInt();
					if (pid == Protocol777.S2C_SET_CHUNK_CACHE_CENTER) {
						chunkCenterIndex = idx;
					} else if (pid == Protocol777.S2C_LEVEL_CHUNK_WITH_LIGHT) {
						if (firstChunkIndex < 0) firstChunkIndex = idx;
						liveChunksSeen.add(WireReader.chunkKey(wr.readInt(), wr.readInt()));
					} else if (pid == Protocol777.S2C_ADD_ENTITY) {
						entitiesAdded.add(wr.readVarInt());
					} else if (pid == Protocol777.S2C_TELEPORT_ENTITY) {
						int eid = wr.readVarInt();
						WireReader.PosMoveRot pmr = WireReader.PosMoveRot.read(wr);
						entityTeleportedPos.put(eid, pmr.pos());
					} else if (pid == Protocol777.S2C_UPDATE_MOB_EFFECT) {
						wr.readVarInt(); // eid
						int effId = wr.readVarInt();
						wr.readVarInt(); // amp
						mobEffectDurations.put(effId, wr.readVarInt());
					} else if (pid == Protocol777.S2C_COOLDOWN) {
						wr.readString(32767);
						cooldownDuration = wr.readVarInt();
					} else if (pid == Protocol777.S2C_TAB_LIST) {
						tabListCount++;
					} else if (pid == Protocol777.S2C_LEVEL_PARTICLES) {
						particleCount++;
					}
				} else if (rec.phase() == Phase.PLAY && rec.c2s() && rec.packetId() == Protocol777.C2S_PLAYER_LOADED) {
					loadedTime = rec.timeMicros();
				}
				idx++;
			}
		}

		// Exact 5 surviving chunks (15..19), zero dead chunks (0..14) and zero tail chunks (50..79)
		assertEquals(5, liveChunksSeen.size());
		for (int cx = 15; cx < 20; cx++) {
			assertTrue(liveChunksSeen.contains(WireReader.chunkKey(cx, 0)));
		}
		assertTrue(chunkCenterIndex >= 0 && chunkCenterIndex < firstChunkIndex, "SetChunkCacheCenter must precede chunks");

		// Exact 2 surviving entities (209, 210) coalesced at X = 10 + 20 = 30.0
		assertEquals(Set.of(209, 210), entitiesAdded);
		assertEquals(30.0, entityTeleportedPos.get(209).x(), 1e-6);
		assertEquals(30.0, entityTeleportedPos.get(210).x(), 1e-6);

		// TPS-aged mob effects & cooldown at 10 TPS (48s = 480 ticks elapsed)
		assertFalse(mobEffectDurations.containsKey(1), "Expired mob effect must be dropped");
		assertEquals(520, mobEffectDurations.get(2));
		assertEquals(-1, mobEffectDurations.get(3));
		assertEquals(120, cooldownDuration);

		// Transient spam dropped / coalesced
		assertEquals(1, tabListCount);
		assertEquals(0, particleCount);

		// TPS timemark alignment at 10 TPS (tick = 100_000 us)
		assertEquals(100_000L, loadedTime);
		RecordingClip newClip = result.clips().getFirst().newClip();
		assertEquals(10 * SEC, newClip.endMicros() - newClip.startMicros());
		assertEquals(0L, (newClip.startMicros() - loadedTime) % 100_000L);
	}

	@Test
	void multiClipSplitUpdatesManifestLabelsPrunesZeroClipsAndIsIdempotent(@TempDir Path tempDir) throws Exception {
		Path packets = Files.createDirectory(tempDir.resolve("packets"));
		Path filtered = Files.createDirectory(tempDir.resolve("filtered"));
		Path whole = Files.createDirectory(filtered.resolve("whole"));

		Path keptRec = packets.resolve("kept.mcrec");
		Path zeroClipRec = packets.resolve("unused.mcrec");

		List<Rec> recs = buildSimpleRecording(100, 120 * SEC);
		writeRecording(keptRec, "conn-kept", "rec-kept", 0, recs);
		writeRecording(zeroClipRec, "conn-zero", "rec-zero", 0, buildSimpleRecording(101, 20 * SEC));
		Files.createSymbolicLink(whole.resolve("kept.mcrec"), keptRec);

		Path manifest = filtered.resolve("clips.jsonl");
		RecordingClip c0 = new RecordingClip(keptRec.toString(), "conn-kept", 1 * SEC, 20 * SEC);
		RecordingClip c1 = new RecordingClip(keptRec.toString(), "conn-kept", 80 * SEC, 100 * SEC);
		Files.writeString(manifest, JSON.toJson(c0) + "\n" + JSON.toJson(c1) + "\n", StandardCharsets.UTF_8);

		// Write matching labels.jsonl.gz
		Path labels = filtered.resolve("labels.jsonl.gz");
		try (BufferedWriter out = new BufferedWriter(new OutputStreamWriter(
				new GZIPOutputStream(Files.newOutputStream(labels)), StandardCharsets.UTF_8))) {
			out.write(labelRowJson(c0, 1 * SEC, 20 * SEC) + "\n");
			out.write(labelRowJson(c1, 80 * SEC, 100 * SEC) + "\n");
		}

		CutMain.Summary summary = CutMain.run(new CutMain.Options(manifest, packets, labels, 2, new CutConfig(), null));
		assertEquals(1, summary.recordingsCut);
		assertEquals(0, summary.recordingsFailed);
		assertEquals(2, summary.clipsWritten);
		assertEquals(1, summary.zeroClipRecordingsDeleted);

		assertFalse(Files.exists(keptRec), "Original split recording should be deleted");
		assertFalse(Files.exists(zeroClipRec), "Zero-clip recording should be pruned");
		assertFalse(Files.exists(whole.resolve("kept.mcrec")), "Dangling whole/ symlink should be removed");

		// Verify rewritten clips.jsonl has 2 standalone files, both readable and with exact durations
		List<RecordingClip> newClips = Files.readAllLines(manifest).stream()
			.filter(l -> !l.isBlank())
			.map(l -> JSON.fromJson(l, RecordingClip.class))
			.toList();
		assertEquals(2, newClips.size());
		assertEquals(19 * SEC, newClips.get(0).endMicros() - newClips.get(0).startMicros());
		assertEquals(20 * SEC, newClips.get(1).endMicros() - newClips.get(1).startMicros());
		assertTrue(Files.isRegularFile(Path.of(newClips.get(0).source())));
		assertTrue(Files.isRegularFile(Path.of(newClips.get(1).source())));

		// Verify labels.jsonl.gz was remapped to match newClips exactly
		List<JsonObject> newLabelRows = new ArrayList<>();
		try (BufferedReader in = new BufferedReader(new InputStreamReader(
				new GZIPInputStream(Files.newInputStream(labels)), StandardCharsets.UTF_8))) {
			String line;
			while ((line = in.readLine()) != null) {
				newLabelRows.add(JsonParser.parseString(line).getAsJsonObject());
			}
		}
		assertEquals(2, newLabelRows.size());
		for (int i = 0; i < 2; i++) {
			RecordingClip lblClip = JSON.fromJson(newLabelRows.get(i).get("clip"), RecordingClip.class);
			assertEquals(newClips.get(i), lblClip);
			JsonObject span = newLabelRows.get(i).getAsJsonArray("spans").get(0).getAsJsonObject();
			assertEquals(newClips.get(i).startMicros(), span.get("startMicros").getAsLong());
			assertEquals(newClips.get(i).endMicros(), span.get("endMicros").getAsLong());
		}

		// Idempotency: running CutMain a second time skips already-cut standalone clips without error
		CutMain.Summary rerun = CutMain.run(new CutMain.Options(manifest, packets, labels, 2, new CutConfig(), null));
		assertEquals(0, rerun.recordingsFailed);
		assertEquals(2, rerun.recordingsAlreadyCut);
		assertEquals(0, rerun.zeroClipRecordingsDeleted);
	}

	@Test
	void failsFastAndPreservesOriginalOnUnknownPacketGapCorruptBundleOrOverlap(@TempDir Path tempDir) throws Exception {
		// 1. Unknown S2C PLAY packet ID -> fails fast, original untouched!
		Path unknownRec = tempDir.resolve("unknown.mcrec");
		List<Rec> unknownRecs = new ArrayList<>(buildSimpleRecording(100, 30 * SEC));
		unknownRecs.add(5, Rec.packet(false, Phase.PLAY, 5 * SEC, new WireWriter().writeVarInt(999).writeByte(1).toByteArray()));
		unknownRecs.sort((a, b) -> Long.compare(a.timeMicros(), b.timeMicros()));
		writeRecording(unknownRec, "c-unk", "r-unk", 0, unknownRecs);
		byte[] origBytes = Files.readAllBytes(unknownRec);

		assertThrows(CutException.class, () -> ClipCutter.cutRecordingInPlace(
			unknownRec, List.of(new RecordingClip(unknownRec.toString(), "c-unk", 20 * SEC, 28 * SEC)),
			new CutConfig(), tempDir.resolve("via")));
		assertTrue(Files.isRegularFile(unknownRec), "Original must NEVER be deleted on error");
		assertEquals(origBytes.length, Files.size(unknownRec));

		// 2. Packet gap marker -> fails fast, original untouched!
		Path gapRec = tempDir.resolve("gap.mcrec");
		List<Rec> gapRecs = new ArrayList<>(buildSimpleRecording(100, 30 * SEC));
		gapRecs.add(new Rec(McrecFormat.FLAG_GAP | (Phase.PLAY.ordinal() << McrecFormat.PHASE_SHIFT), 10 * SEC, new byte[]{1, 10}));
		gapRecs.sort((a, b) -> Long.compare(a.timeMicros(), b.timeMicros()));
		writeRecording(gapRec, "c-gap", "r-gap", 0, gapRecs);

		assertThrows(CutException.class, () -> ClipCutter.cutRecordingInPlace(
			gapRec, List.of(new RecordingClip(gapRec.toString(), "c-gap", 20 * SEC, 28 * SEC)),
			new CutConfig(), tempDir.resolve("via")));
		assertTrue(Files.isRegularFile(gapRec));

		// 3. Unbalanced bundle delimiter -> fails fast, original untouched!
		Path bundleRec = tempDir.resolve("bundle.mcrec");
		List<Rec> bundleRecs = new ArrayList<>(buildSimpleRecording(100, 30 * SEC));
		bundleRecs.add(Rec.packet(false, Phase.PLAY, 10 * SEC, new WireWriter().writeVarInt(Protocol777.S2C_BUNDLE_DELIMITER).toByteArray()));
		bundleRecs.sort((a, b) -> Long.compare(a.timeMicros(), b.timeMicros()));
		writeRecording(bundleRec, "c-bun", "r-bun", 0, bundleRecs);

		assertThrows(CutException.class, () -> ClipCutter.cutRecordingInPlace(
			bundleRec, List.of(new RecordingClip(bundleRec.toString(), "c-bun", 20 * SEC, 28 * SEC)),
			new CutConfig(), tempDir.resolve("via")));
		assertTrue(Files.isRegularFile(bundleRec));

		// 4. Overlapping clips -> fails fast, original untouched!
		Path overlapRec = tempDir.resolve("overlap.mcrec");
		writeRecording(overlapRec, "c-ov", "r-ov", 0, buildSimpleRecording(100, 40 * SEC));
		assertThrows(CutException.class, () -> ClipCutter.cutRecordingInPlace(
			overlapRec,
			List.of(
				new RecordingClip(overlapRec.toString(), "c-ov", 10 * SEC, 25 * SEC),
				new RecordingClip(overlapRec.toString(), "c-ov", 20 * SEC, 35 * SEC)
			),
			new CutConfig(), tempDir.resolve("via")));
		assertTrue(Files.isRegularFile(overlapRec));

		// 5. Partial failure in CutMain does NOT prune zero-clip recordings and leaves failing source intact!
		Path batchDir = Files.createDirectory(tempDir.resolve("batch"));
		Path good = batchDir.resolve("good.mcrec");
		Path bad = batchDir.resolve("bad.mcrec");
		Path unused = batchDir.resolve("unused.mcrec");
		writeRecording(good, "c-good", "r-good", 0, buildSimpleRecording(100, 40 * SEC));
		writeRecording(bad, "c-bad", "r-bad", 0, unknownRecs);
		writeRecording(unused, "c-unused", "r-unused", 0, buildSimpleRecording(102, 20 * SEC));

		Path manifest = tempDir.resolve("batch-clips.jsonl");
		Files.writeString(manifest,
			JSON.toJson(new RecordingClip(good.toString(), "c-good", 20 * SEC, 35 * SEC)) + "\n"
				+ JSON.toJson(new RecordingClip(bad.toString(), "c-bad", 20 * SEC, 28 * SEC)) + "\n");

		CutMain.Summary summary = CutMain.run(new CutMain.Options(manifest, batchDir, null, 1, new CutConfig(), null));
		assertEquals(1, summary.recordingsCut);
		assertEquals(1, summary.recordingsFailed);
		assertTrue(Files.isRegularFile(bad), "Failing recording must never be deleted");
		assertTrue(Files.isRegularFile(unused), "Zero-clip pruning must be skipped when any recording fails");
	}

	@Test
	void preservesExactFrameGridPhaseAndPingCompensatedEffects(@TempDir Path tempDir) throws IOException {
		List<Rec> recs = new ArrayList<>();
		recs.add(Rec.packet(false, Phase.CONFIGURATION, 0, new byte[]{1, 2}));
		recs.add(Rec.packet(false, Phase.PLAY, 10_000, loginPacket(1)));
		recs.add(Rec.packet(false, Phase.PLAY, 20_000, chunkCacheRadius(8)));
		recs.add(Rec.packet(false, Phase.PLAY, 25_000, chunkCacheCenter(0, 0)));
		recs.add(Rec.packet(false, Phase.PLAY, 30_000, chunkPacket(0, 0, 2048)));
		// Non-aligned PlayerLoaded timestamp (37,421 us phase!)
		long origLoaded = 1_037_421L;
		recs.add(Rec.packet(true, Phase.PLAY, origLoaded, WireWriter.c2sPlayerLoaded()));
		// Effect added at 10s with duration 600 ticks (30s at 20 TPS); ping = 100ms (2 ticks)
		recs.add(Rec.packet(false, Phase.PLAY, 10 * SEC, WireWriter.s2cUpdateMobEffect(1, 5, 0, 600, (byte) 0x03)));
		for (long t = origLoaded + 50_000L; t <= 40 * SEC; t += 50_000L) {
			recs.add(Rec.packet(true, Phase.PLAY, t, WireWriter.c2sMovePlayerPosRot(0.0, 64.0, 0.0, 0.0F, 0.0F, true, false)));
			recs.add(Rec.packet(true, Phase.PLAY, t, WireWriter.c2sClientTickEnd()));
		}

		Path src = tempDir.resolve("phase_test.mcrec");
		writeRecording(src, "conn-phase", "rec-phase", 100, recs);

		long origClipStart = 30 * SEC;
		long origClipEnd = 38 * SEC;
		CutConfig cfg = new CutConfig();
		cfg.prerollSeconds = 2.0; // origKeepStart = 28s
		cfg.postrollSeconds = 1.0;

		ClipCutter.RecordingCutResult res = ClipCutter.cutRecordingInPlace(
			src, List.of(new RecordingClip(src.toString(), "conn-phase", origClipStart, origClipEnd)), cfg, tempDir);
		ClipCutter.CutClipResult clip = res.clips().getFirst();

		long cutLoaded = -1;
		long effectTime = -1;
		int effectDuration = -1;
		int c2sCarriedCount = 0;
		try (RecordingReader r = Recording.open(clip.outputFile()).reader()) {
			McrecHeader h = r.header();
			assertFalse(h.json().has("rawC2S"));
			assertFalse(h.json().has("bootstrapRecords"));
			Rec rec;
			while ((rec = r.next()) != null) {
				if (rec.phase() != Phase.PLAY) {
					continue;
				}
				int pid = rec.packetId();
				if (rec.c2s() && pid == Protocol777.C2S_PLAYER_LOADED && cutLoaded < 0) {
					cutLoaded = rec.timeMicros();
				} else if (rec.c2s() && pid == Protocol777.C2S_SET_CARRIED_ITEM) {
					c2sCarriedCount++;
				} else if (!rec.c2s() && pid == Protocol777.S2C_UPDATE_MOB_EFFECT) {
					WireReader wr = new WireReader(rec.data());
					wr.readVarInt();
					wr.readVarInt();
					wr.readVarInt();
					wr.readVarInt();
					effectDuration = wr.readVarInt();
					effectTime = rec.timeMicros();
				}
			}
		}

		// Exact FramePacer phase preservation modulo 1s (and 50ms)
		assertEquals(Math.floorMod(origClipStart - origLoaded, SEC),
			Math.floorMod(clip.newClip().startMicros() - cutLoaded, SEC),
			"Cut clip must preserve exact FramePacer grid phase");
		assertEquals(0, c2sCarriedCount, "No redundant synthetic C2S SetCarriedItem should be emitted");
		// First record at >= 28s is 28_037_421 us; timed sync S2C is emitted at keepStartNew - ping (100ms)
		long effectiveOrigKeepStart = origLoaded + 540L * 50_000L; // 28_037_421 us
		long keepStartNew = effectiveOrigKeepStart - clip.timeShiftMicros();
		assertEquals(keepStartNew - 100_000L, effectTime, "Timed sync S2C must be emitted at keepStartNew - ping");
		// At effectiveOrigKeepStart (28.037421s), elapsed since 10s + 0.1s ping = 17.937421s = 359 ticks -> 600 - 359 = 241 ticks
		assertEquals(241, effectDuration, "Effect duration must compensate for both ping and pre-clip ticks");
	}

	@Test
	void preservesClipEndClockWhenFormatV2EndsWithTrailingRawRecords(@TempDir Path tempDir) throws IOException {
		List<Rec> recs = buildSimpleRecording(1, 29 * SEC + 950_000L);
		// Simulate format-v2 recording whose final record at 30.0s is a skipped FLAG_RAW C2S frame
		recs.add(new Rec(McrecFormat.FLAG_C2S | (Phase.PLAY.ordinal() << McrecFormat.PHASE_SHIFT) | McrecFormat.FLAG_RAW,
			30 * SEC, new byte[]{0x01, 0x02}));

		Path src = tempDir.resolve("trailing_raw.mcrec");
		writeRecording(src, "conn-raw-eof", "rec-raw-eof", 0, recs);

		ClipCutter.RecordingCutResult res = ClipCutter.cutRecordingInPlace(
			src, List.of(new RecordingClip(src.toString(), "conn-raw-eof", 20 * SEC, 30 * SEC)),
			new CutConfig(), tempDir);
		ClipCutter.CutClipResult clip = res.clips().getFirst();

		long lastTime = -1;
		try (RecordingReader r = Recording.open(clip.outputFile()).reader()) {
			Rec rec;
			while ((rec = r.next()) != null) {
				lastTime = rec.timeMicros();
			}
		}
		assertTrue(lastTime >= clip.newClip().endMicros(),
			"Cut clip stream must reach endMicros even when original ended on a skipped FLAG_RAW frame");
	}

	@Test
	void staleS2CHeldSlotDoesNotClobberLaterClientSlotSwitch(@TempDir Path tempDir) throws IOException {
		List<Rec> recs = buildSimpleRecording(1, 30 * SEC);
		// Early S2C_SET_HELD_SLOT(2) followed later by C2S_SET_CARRIED_ITEM(5) before clip start
		recs.add(5, Rec.packet(false, Phase.PLAY, 35_000, WireWriter.s2cSetHeldSlot(2)));
		recs.add(Rec.packet(true, Phase.PLAY, 10 * SEC, WireWriter.c2sSetCarriedItem(5)));
		recs.sort(java.util.Comparator.comparingLong(Rec::timeMicros));

		Path src = tempDir.resolve("held_slot.mcrec");
		writeRecording(src, "conn-slot", "rec-slot", 0, recs);

		ClipCutter.RecordingCutResult res = ClipCutter.cutRecordingInPlace(
			src, List.of(new RecordingClip(src.toString(), "conn-slot", 20 * SEC, 28 * SEC)),
			new CutConfig(), tempDir);
		ClipCutter.CutClipResult clip = res.clips().getFirst();

		List<Integer> emittedSlots = new ArrayList<>();
		int lastClientSlot = -1;
		try (RecordingReader r = Recording.open(clip.outputFile()).reader()) {
			Rec rec;
			while ((rec = r.next()) != null) {
				if (rec.phase() == Phase.PLAY && rec.c2s() && rec.packetId() == Protocol777.C2S_SET_CARRIED_ITEM) {
					lastClientSlot = rec.data()[2];
				}
				if (rec.phase() == Phase.PLAY && !rec.c2s() && rec.packetId() == Protocol777.S2C_SET_HELD_SLOT) {
					WireReader wr = new WireReader(rec.data());
					wr.readVarInt();
					emittedSlots.add(wr.readVarInt());
				}
			}
		}
		// Slot 5 was never used, so a pruned replay keeps 2; the C2S switch that follows gives an unpruned one 5.
		assertEquals(List.of(2), emittedSlots);
		assertEquals(5, lastClientSlot);
	}

	@Test
	void dayClockSurvivesTimePacketsWithoutClocks(@TempDir Path dir) throws IOException {
		List<Rec> out = cutWith(dir, Rec.packet(false, Phase.PLAY, 15_000, setTime(1000, 0, 13000)),
			Rec.packet(false, Phase.PLAY, 10 * SEC, setTime(1200)));
		WireReader r = new WireReader(packets(out, false, Protocol777.S2C_SET_TIME).getLast().data());
		r.readVarInt();
		assertEquals(1360, r.readLong()); // 18 s, 8 s after the last packet
		assertEquals(1, r.readVarInt());
		assertEquals(0, r.readVarInt());
		assertEquals(13360, r.readVarLong());
	}

	@Test
	void weatherEndsWithTheDimensionAndKeepsItsLastLevel(@TempDir Path dir) throws IOException {
		Rec level = Rec.packet(false, Phase.PLAY, 2 * SEC, WireWriter.s2cGameEvent(Protocol777.GAME_EVENT_RAIN_LEVEL_CHANGE, 1.0F));
		Rec stop = Rec.packet(false, Phase.PLAY, 3 * SEC, WireWriter.s2cGameEvent(Protocol777.GAME_EVENT_STOP_RAINING, 0.0F));
		Rec dry = Rec.packet(false, Phase.PLAY, 3 * SEC + 1, WireWriter.s2cGameEvent(Protocol777.GAME_EVENT_RAIN_LEVEL_CHANGE, 0.0F));
		List<Float> levels = rainLevels(cutWith(Files.createDirectory(dir.resolve("a")), level, stop, dry));
		assertEquals(List.of(0.0F), levels, "STOP_RAINING must not be emitted after the level");
		assertEquals(List.of(), rainLevels(cutWith(Files.createDirectory(dir.resolve("b")), level,
			Rec.packet(false, Phase.PLAY, 4 * SEC, respawnPacket("minecraft:the_nether")),
			Rec.packet(false, Phase.PLAY, 5 * SEC, chunkPacket(0, 0, 64)))));
	}

	private static List<Float> rainLevels(List<Rec> records) throws CutException {
		List<Float> levels = new ArrayList<>();
		for (Rec rec : packets(records, false, Protocol777.S2C_GAME_EVENT)) {
			WireReader r = new WireReader(rec.data());
			r.readVarInt();
			int event = r.readUnsignedByte();
			if (event != Protocol777.GAME_EVENT_LEVEL_CHUNKS_LOAD_START) {
				assertEquals(Protocol777.GAME_EVENT_RAIN_LEVEL_CHANGE, event);
				levels.add(r.readFloat());
			}
		}
		return levels;
	}

	@Test
	void unusedSlotSwitchKeepsItsMeaningForPruning(@TempDir Path dir) throws IOException {
		Rec use = Rec.packet(true, Phase.PLAY, 6 * SEC, playerAction(Protocol777.ACTION_SWAP_OFFHAND));
		Rec first = Rec.packet(true, Phase.PLAY, 5 * SEC, WireWriter.c2sSetCarriedItem(6));
		Rec idle = Rec.packet(true, Phase.PLAY, 10 * SEC, WireWriter.c2sSetCarriedItem(2));
		List<Rec> unused = cutWith(Files.createDirectory(dir.resolve("a")), first, use, idle);
		assertEquals(6, packets(unused, false, Protocol777.S2C_SET_HELD_SLOT).getLast().data()[1]);
		assertEquals(2, packets(unused, true, Protocol777.C2S_SET_CARRIED_ITEM).getLast().data()[2]);
		assertEquals(0, packets(unused, true, Protocol777.C2S_PLAYER_ACTION).size());

		// Used only long after the clip: the pruning needs to see that use.
		List<Rec> usedLater = cutWith(Files.createDirectory(dir.resolve("b")), first, use, idle,
			Rec.packet(true, Phase.PLAY, 50 * SEC, playerAction(Protocol777.ACTION_SWAP_OFFHAND)));
		assertEquals(Protocol777.C2S_PLAYER_ACTION, usedLater.getLast().packetId());
	}

	@Test
	void droppedItemsAndOpenDigsAreRepeated(@TempDir Path dir) throws IOException {
		List<Rec> extra = new ArrayList<>();
		extra.add(Rec.packet(true, Phase.PLAY, 5 * SEC, WireWriter.c2sSetCarriedItem(3)));
		extra.add(Rec.packet(true, Phase.PLAY, 6 * SEC, playerAction(Protocol777.ACTION_DROP_ITEM)));
		extra.add(Rec.packet(true, Phase.PLAY, 17 * SEC, playerAction(Protocol777.ACTION_START_DESTROY)));
		for (long t = 17 * SEC + 10_000; t < 18 * SEC; t += 50_000) {
			extra.add(Rec.packet(true, Phase.PLAY, t, WireWriter.c2sPunch()));
		}
		List<Rec> out = cutWith(dir, extra.toArray(Rec[]::new));
		List<Integer> actions = packets(out, true, Protocol777.C2S_PLAYER_ACTION).stream().map(r -> (int) r.data()[1]).toList();
		assertEquals(List.of(Protocol777.ACTION_DROP_ITEM, Protocol777.ACTION_START_DESTROY), actions);
		// The start tick plus the 18 finished ticks before the 18 s keep start.
		assertEquals(19, packets(out, true, Protocol777.C2S_PUNCH).size());
	}

	@Test
	void interruptedRunResumesFromTheJournal(@TempDir Path dir) throws Exception {
		Path src = dir.resolve("one.mcrec");
		writeRecording(src, "conn", "rec", 0, buildSimpleRecording(1, 60 * SEC));
		Path manifest = dir.resolve("clips.jsonl");
		RecordingClip clip = new RecordingClip(src.toString(), "conn", 20 * SEC, 28 * SEC);
		Files.writeString(manifest, JSON.toJson(clip) + "\n");
		RecordingClip cut;
		// The recording was cut and deleted, but the process died before the manifest was rewritten.
		try (CutJournal journal = CutJournal.open(manifest)) {
			cut = ClipCutter.cutRecordingInPlace(src, List.of(clip), new CutConfig(), dir, journal::record).clips().getFirst().newClip();
		}
		assertFalse(Files.exists(src));
		CutMain.Summary summary = CutMain.run(new CutMain.Options(manifest, null, null, 1, new CutConfig(), null));
		assertEquals(0, summary.recordingsFailed, "Errors: " + summary.errors);
		assertEquals(cut, JSON.fromJson(Files.readString(manifest), RecordingClip.class));
		assertFalse(Files.exists(dir.resolve(".clips.jsonl.cut-journal")));
	}

	@Test
	void pruningKeepsRecordingsThatArrivedAfterTheSelection(@TempDir Path dir) throws Exception {
		Path packets = Files.createDirectory(dir.resolve("packets"));
		Path src = packets.resolve("one.mcrec");
		writeRecording(src, "conn", "rec", 0, buildSimpleRecording(1, 60 * SEC));
		Path manifest = dir.resolve("clips.jsonl");
		Files.writeString(manifest, JSON.toJson(new RecordingClip(src.toString(), "conn", 20 * SEC, 28 * SEC)) + "\n");
		Thread.sleep(20);
		Path late = packets.resolve("late.mcrec");
		writeRecording(late, "late", "late", 0, buildSimpleRecording(1, 20 * SEC));
		Files.setLastModifiedTime(late, java.nio.file.attribute.FileTime.fromMillis(0)); // as rsync -t does
		CutMain.Summary summary = CutMain.run(new CutMain.Options(manifest, packets, null, 1, new CutConfig(), null));
		assertEquals(0, summary.zeroClipRecordingsDeleted);
		assertTrue(Files.exists(late));
	}

	// ---- Helpers ---------------------------------------------------------------------------------

	private static List<Rec> buildSimpleRecording(int playerId, long durationMicros) {
		List<Rec> recs = new ArrayList<>();
		recs.add(Rec.packet(false, Phase.CONFIGURATION, 0, new byte[]{1, 2}));
		recs.add(Rec.packet(false, Phase.PLAY, 10_000, loginPacket(playerId)));
		recs.add(Rec.packet(false, Phase.PLAY, 20_000, chunkCacheRadius(8)));
		recs.add(Rec.packet(false, Phase.PLAY, 25_000, chunkCacheCenter(0, 0)));
		for (int cx = -2; cx <= 2; cx++) {
			recs.add(Rec.packet(false, Phase.PLAY, 30_000 + (cx + 2) * 1000L, chunkPacket(cx, 0, 2048)));
		}
		recs.add(Rec.packet(true, Phase.PLAY, SEC, WireWriter.c2sPlayerLoaded()));
		for (long t = SEC + 50_000L; t <= durationMicros; t += 50_000L) {
			recs.add(Rec.packet(true, Phase.PLAY, t, WireWriter.c2sMovePlayerPosRot(t / 1e6, 64.0, 0.0, 0.0F, 0.0F, true, false)));
			recs.add(Rec.packet(true, Phase.PLAY, t, WireWriter.c2sClientTickEnd()));
		}
		return recs;
	}

	private static void writeRecording(Path target, String connectionId, String recordingId, int pingMillis, List<Rec> recs) throws IOException {
		JsonObject json = new JsonObject();
		json.addProperty("formatVersion", McrecFormat.FORMAT_VERSION);
		json.addProperty("protocolVersion", Protocol777.PROTOCOL_VERSION);
		json.addProperty("serverProtocolVersion", Protocol777.PROTOCOL_VERSION);
		json.addProperty("minecraftVersion", "26.3");
		json.addProperty("playerName", "Tester");
		json.addProperty("playerUuid", UUID.randomUUID().toString());
		json.addProperty("connectionId", connectionId);
		json.addProperty("recordingId", recordingId);
		json.addProperty("segmentStartMicros", 0L);
		json.addProperty("pingMillis", pingMillis);
		json.addProperty("bootstrapComplete", true);
		try (SegmentWriter w = new SegmentWriter(target, new McrecHeader(json))) {
			for (Rec r : recs) {
				w.write(r);
			}
		}
	}

	private static String labelRowJson(RecordingClip clip, long start, long end) {
		JsonObject row = new JsonObject();
		row.add("clip", JSON.toJsonTree(clip));
		row.addProperty("dominant", "traveling");
		JsonArray spans = new JsonArray();
		JsonObject sp = new JsonObject();
		sp.addProperty("startMicros", start);
		sp.addProperty("endMicros", end);
		sp.addProperty("label", "traveling");
		sp.addProperty("evidence", "movement");
		sp.addProperty("supported", true);
		spans.add(sp);
		row.add("spans", spans);
		return JSON.toJson(row);
	}

	private static byte[] loginPacket(int playerId) {
		return new WireWriter().writeVarInt(Protocol777.S2C_LOGIN).writeInt(playerId).writeBoolean(false)
			.writeVarInt(0).writeVarInt(20).writeVarInt(8).writeVarInt(8)
			.writeBoolean(false).writeBoolean(true).writeBoolean(false)
			.writeVarInt(0).writeString("minecraft:overworld").toByteArray();
	}

	private static byte[] respawnPacket(String dimension) {
		return new WireWriter().writeVarInt(Protocol777.S2C_RESPAWN).writeVarInt(0).writeString(dimension).writeByte(3).toByteArray();
	}

	private static byte[] setTime(long gameTime, long... clockIdAndTicks) {
		WireWriter w = new WireWriter().writeVarInt(Protocol777.S2C_SET_TIME).writeLong(gameTime).writeVarInt(clockIdAndTicks.length / 2);
		for (int i = 0; i < clockIdAndTicks.length; i += 2) {
			w.writeVarInt((int) clockIdAndTicks[i]).writeVarLong(clockIdAndTicks[i + 1]).writeFloat(0.0F).writeFloat(1.0F);
		}
		return w.toByteArray();
	}

	private static byte[] playerAction(int action) {
		return new WireWriter().writeVarInt(Protocol777.C2S_PLAYER_ACTION).writeVarInt(action).writeLong(64L)
			.writeByte(0).writeVarInt(1).toByteArray();
	}

	/** Cuts {@code [20 s, 28 s)} of a 60 s recording with {@code extra} records mixed in; returns the clip's records. */
	private static List<Rec> cutWith(Path dir, Rec... extra) throws IOException {
		List<Rec> recs = buildSimpleRecording(1, 60 * SEC);
		recs.addAll(List.of(extra));
		recs.sort(java.util.Comparator.comparingLong(Rec::timeMicros));
		Path src = dir.resolve("source.mcrec");
		writeRecording(src, "conn", "rec", 0, recs);
		Path out = ClipCutter.cutRecordingInPlace(src, List.of(new RecordingClip(src.toString(), "conn", 20 * SEC, 28 * SEC)),
			new CutConfig(), dir).clips().getFirst().outputFile();
		List<Rec> records = new ArrayList<>();
		try (RecordingReader r = Recording.open(out).reader()) {
			for (Rec rec = r.next(); rec != null; rec = r.next()) {
				records.add(rec);
			}
		}
		return records;
	}

	private static List<Rec> packets(List<Rec> records, boolean c2s, int id) {
		return records.stream().filter(r -> r.phase() == Phase.PLAY && r.c2s() == c2s && r.packetId() == id).toList();
	}

	private static byte[] chunkCacheRadius(int r) {
		return new WireWriter().writeVarInt(Protocol777.S2C_SET_CHUNK_CACHE_RADIUS).writeVarInt(r).toByteArray();
	}

	private static byte[] chunkCacheCenter(int x, int z) {
		return new WireWriter().writeVarInt(Protocol777.S2C_SET_CHUNK_CACHE_CENTER).writeVarInt(x).writeVarInt(z).toByteArray();
	}

	private static byte[] chunkPacket(int cx, int cz, int payloadSize) {
		WireWriter w = new WireWriter().writeVarInt(Protocol777.S2C_LEVEL_CHUNK_WITH_LIGHT).writeInt(cx).writeInt(cz);
		byte[] pad = new byte[payloadSize];
		new java.util.Random(cx * 341873128712L + cz * 132897987541L).nextBytes(pad);
		w.writeBytes(pad);
		return w.toByteArray();
	}

	private static byte[] forgetChunk(int cx, int cz) {
		long packed = ((long) cz << 32) | (cx & 0xFFFFFFFFL);
		return new WireWriter().writeVarInt(Protocol777.S2C_FORGET_LEVEL_CHUNK).writeLong(packed).toByteArray();
	}

	private static byte[] blockUpdate(int x, int y, int z, int stateId) {
		long packed = (((long) x & 0x3FFFFFFL) << 38) | (((long) z & 0x3FFFFFFL) << 12) | ((long) y & 0xFFFL);
		return new WireWriter().writeVarInt(Protocol777.S2C_BLOCK_UPDATE).writeLong(packed).writeVarInt(stateId).toByteArray();
	}

	private static byte[] addEntity(int eid, double x, double y, double z) {
		return new WireWriter()
			.writeVarInt(Protocol777.S2C_ADD_ENTITY)
			.writeVarInt(eid)
			.writeLong(0L).writeLong(eid)
			.writeVarInt(1)
			.writeDouble(x).writeDouble(y).writeDouble(z)
			.writeByte(0) // LpVec3.ZERO
			.writeByte(0).writeByte(0).writeByte(0)
			.writeVarInt(0)
			.toByteArray();
	}

	private static byte[] moveEntityPos(int eid, short xa, short ya, short za, boolean onGround) {
		return new WireWriter()
			.writeVarInt(Protocol777.S2C_MOVE_ENTITY_POS)
			.writeVarInt(eid)
			.writeVarInt(onGround ? 1 : 0) // linear (stepCount = 0)
			.writeShort(xa).writeShort(ya).writeShort(za)
			.toByteArray();
	}

	private static byte[] removeEntities(int... ids) {
		WireWriter w = new WireWriter().writeVarInt(Protocol777.S2C_REMOVE_ENTITIES).writeVarInt(ids.length);
		for (int id : ids) {
			w.writeVarInt(id);
		}
		return w.toByteArray();
	}

	private static byte[] tickingState(float rate, boolean frozen) {
		return new WireWriter().writeVarInt(Protocol777.S2C_TICKING_STATE).writeFloat(rate).writeBoolean(frozen).toByteArray();
	}

	private static byte[] tabListPacket(int size) {
		return dummyPacket(Protocol777.S2C_TAB_LIST, size);
	}

	private static byte[] dummyPacket(int id, int size) {
		return new WireWriter().writeVarInt(id).writeBytes(new byte[size]).toByteArray();
	}
}
