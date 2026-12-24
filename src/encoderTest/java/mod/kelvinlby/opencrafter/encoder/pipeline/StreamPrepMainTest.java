package mod.kelvinlby.opencrafter.encoder.pipeline;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import mod.kelvinlby.opencrafter.encoder.config.EncodeConfig;
import mod.kelvinlby.opencrafter.encoder.config.Job;
import mod.kelvinlby.opencrafter.encoder.format.EncoderVersion;
import mod.kelvinlby.opencrafter.encoder.format.McrecHeader;
import mod.kelvinlby.opencrafter.encoder.format.Phase;
import mod.kelvinlby.opencrafter.encoder.format.Rec;
import mod.kelvinlby.opencrafter.encoder.format.RecordingClip;
import mod.kelvinlby.opencrafter.encoder.format.SegmentWriter;
import mod.kelvinlby.opencrafter.encoder.translate.TranslationException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StreamPrepMainTest {
	@Test
	void resolvesCpuDeviceEnvWithProtocolMetadata() throws Exception {
		JsonObject result = StreamPrepMain.resolveDevice(new String[]{"--gpu", "cpu"});
		assertEquals("cpu", result.get("kind").getAsString());
		assertEquals(EncoderVersion.protocolVersion(), result.get("nativeProtocol").getAsInt());
		assertEquals(EncoderVersion.minecraftVersion(), result.get("minecraftVersion").getAsString());
		assertEquals(EncoderVersion.dataVersion(), result.get("dataVersion").getAsInt());
		JsonObject env = result.getAsJsonObject("env");
		assertEquals("true", env.get("LIBGL_ALWAYS_SOFTWARE").getAsString());
		assertEquals("llvmpipe", env.get("GALLIUM_DRIVER").getAsString());
		assertTrue(result.getAsJsonArray("unset").size() > 0);
	}

	@Test
	void emitsJsonToFileWhenJsonOutGiven(@TempDir Path temp) throws Exception {
		Path out = temp.resolve("nested/device.json");
		Object result = StreamPrepMain.execute("resolve-device", new String[]{"--gpu", "cpu", "--json-out", out.toString()});
		StreamPrepMain.emit(result, out.toString());
		JsonObject parsed = JsonParser.parseString(Files.readString(out)).getAsJsonObject();
		assertEquals("cpu", parsed.get("kind").getAsString());
		assertEquals(EncoderVersion.protocolVersion(), parsed.get("nativeProtocol").getAsInt());
	}

	@Test
	void preparesIsolatedWorkerProfileWithOptionalDataVersion(@TempDir Path temp) throws Exception {
		Path profile = Files.createDirectory(temp.resolve("profile"));
		Files.createDirectory(profile.resolve("mods"));
		Files.writeString(profile.resolve("mods/example.jar"), "jar");
		Files.writeString(profile.resolve("options.txt"), "fullscreen:true\nfov:0.5\n");
		Files.createDirectory(profile.resolve("saves"));
		Files.writeString(profile.resolve("saves/world.dat"), "skip");

		Path target = temp.resolve("worker-game");
		JsonObject result = StreamPrepMain.prepareProfile(new String[]{
			"--profile", profile.toString(),
			"--target", target.toString(),
			"--backend", "opengl",
			"--data-version", "9999"
		});
		assertEquals(target.toAbsolutePath().toString(), result.get("gameDir").getAsString());
		assertEquals(9999, result.get("dataVersion").getAsInt());
		assertTrue(Files.isSymbolicLink(target.resolve("mods")));
		assertFalse(Files.exists(target.resolve("saves")));
		String options = Files.readString(target.resolve("options.txt"));
		assertTrue(options.contains("fullscreen:false"));
		assertTrue(options.contains("preferredGraphicsBackend:\"opengl\""));
		assertTrue(options.contains("version:9999"));
		assertTrue(options.contains("fov:0.5"));
	}

	@Test
	void translateRespectsViaEnabledFlag(@TempDir Path temp) throws Exception {
		Path oldRec = temp.resolve("old.mcrec");
		JsonObject oldHeader = new JsonObject();
		oldHeader.addProperty("formatVersion", 1);
		oldHeader.addProperty("serverProtocolVersion", 767);
		oldHeader.addProperty("minecraftVersion", "1.21.1");
		try (SegmentWriter w = new SegmentWriter(oldRec, new McrecHeader(oldHeader))) {
			w.write(Rec.packet(false, Phase.PLAY, 0, new byte[]{1}));
		}
		assertThrows(TranslationException.class, () -> StreamPrepMain.translate(new String[]{
			"--input", oldRec.toString(),
			"--output", temp.resolve("out.mcrec").toString(),
			"--work", temp.resolve("work").toString(),
			"--via-enabled=false"
		}));

		Path nativeRec = temp.resolve("native.mcrec");
		JsonObject nativeHeader = new JsonObject();
		nativeHeader.addProperty("formatVersion", 1);
		nativeHeader.addProperty("serverProtocolVersion", EncoderVersion.protocolVersion());
		nativeHeader.addProperty("minecraftVersion", EncoderVersion.minecraftVersion());
		try (SegmentWriter w = new SegmentWriter(nativeRec, new McrecHeader(nativeHeader))) {
			w.write(Rec.packet(false, Phase.PLAY, 0, new byte[]{1}));
		}
		JsonObject res = StreamPrepMain.translate(new String[]{
			"--input", nativeRec.toString(),
			"--output", temp.resolve("out-native.mcrec").toString(),
			"--work", temp.resolve("work").toString(),
			"--via-enabled=false",
			"--max-failure-share=0.05"
		});
		assertFalse(res.get("translated").getAsBoolean());
		assertEquals(nativeRec.toAbsolutePath().toString(), res.get("playable").getAsString());
	}

	@Test
	void workerProfileRewritesRelativeSymlinksPointingOutsideProfile(@TempDir Path temp) throws Exception {
		Path externalDir = Files.createDirectory(temp.resolve("external"));
		Path sharedFile = externalDir.resolve("shared.cfg");
		Files.writeString(sharedFile, "shared-content");

		Path profile = Files.createDirectory(temp.resolve("profile"));
		Path configDir = Files.createDirectory(profile.resolve("config"));
		Files.writeString(configDir.resolve("local.cfg"), "local-content");
		// Relative symlink inside profile pointing outside profile (top-level and nested).
		Files.createSymbolicLink(profile.resolve("ext.cfg"), Path.of("../external/shared.cfg"));
		Files.createSymbolicLink(configDir.resolve("nested-ext.cfg"), Path.of("../../external/shared.cfg"));
		// Relative symlink inside profile pointing to another file inside profile.
		Files.createSymbolicLink(configDir.resolve("local-link.cfg"), Path.of("local.cfg"));

		// Target is at a different directory depth so verbatim relative symlinks outside profile would dangle.
		Path target = temp.resolve("deep/nested/worker-game");
		WorkerProfile.prepare(profile, target, "profile");

		Path copiedTop = target.resolve("ext.cfg");
		Path copiedNested = target.resolve("config/nested-ext.cfg");
		Path copiedLocal = target.resolve("config/local-link.cfg");

		assertTrue(Files.isSymbolicLink(copiedTop));
		assertTrue(Files.readSymbolicLink(copiedTop).isAbsolute());
		assertEquals(sharedFile.toRealPath(), copiedTop.toRealPath());
		assertEquals("shared-content", Files.readString(copiedTop));

		assertTrue(Files.isSymbolicLink(copiedNested));
		assertTrue(Files.readSymbolicLink(copiedNested).isAbsolute());
		assertEquals(sharedFile.toRealPath(), copiedNested.toRealPath());
		assertEquals("shared-content", Files.readString(copiedNested));

		assertTrue(Files.isSymbolicLink(copiedLocal));
		assertFalse(Files.readSymbolicLink(copiedLocal).isAbsolute());
		assertEquals("local-content", Files.readString(copiedLocal));
	}

	@Test
	void handlesJsonNullConnectionIdAndSyntheticClipHeaders(@TempDir Path temp) throws Exception {
		// StreamPrepMain.scan must not crash when connectionId is JSON null.
		Path recFile = temp.resolve("null-conn.mcrec");
		JsonObject h = new JsonObject();
		h.addProperty("formatVersion", 1);
		h.addProperty("serverProtocolVersion", EncoderVersion.protocolVersion());
		h.addProperty("minecraftVersion", EncoderVersion.minecraftVersion());
		h.add("connectionId", JsonNull.INSTANCE);
		try (SegmentWriter w = new SegmentWriter(recFile, new McrecHeader(h))) {
			w.write(Rec.packet(false, Phase.PLAY, 0, new byte[]{1}));
		}
		JsonArray scanned = StreamPrepMain.scan(new String[]{"--input", recFile.toString()});
		assertEquals(1, scanned.size());
		JsonObject row = scanned.get(0).getAsJsonObject();
		assertFalse(row.has("error"), row.toString());
		assertFalse(row.has("connectionId"));

		// EncodeMain.clipMatchesHeader accepts synthetic file: clips and sessionId fallback when connectionId is absent/null.
		McrecHeader nullConnHeader = new McrecHeader(h);
		RecordingClip syntheticClip = new RecordingClip(recFile.toString(), "file:sub/null-conn.mcrec", 0, 1000);
		assertTrue(EncodeMain.clipMatchesHeader(syntheticClip, nullConnHeader));

		JsonObject sessionJson = new JsonObject();
		sessionJson.addProperty("sessionId", "sess-42");
		McrecHeader sessionHeader = new McrecHeader(sessionJson);
		assertTrue(EncodeMain.clipMatchesHeader(new RecordingClip(recFile.toString(), "sess-42", 0, 1000), sessionHeader));
		assertFalse(EncodeMain.clipMatchesHeader(new RecordingClip(recFile.toString(), "wrong-sess", 0, 1000), sessionHeader));

		JsonObject explicitJson = new JsonObject();
		explicitJson.addProperty("connectionId", "conn-1");
		McrecHeader explicitHeader = new McrecHeader(explicitJson);
		assertTrue(EncodeMain.clipMatchesHeader(new RecordingClip(recFile.toString(), "conn-1", 0, 1000), explicitHeader));
		assertFalse(EncodeMain.clipMatchesHeader(syntheticClip, explicitHeader));
	}

	@Test
	void workerPoolPreservesSharedViaCacheAndDeletesEphemeralCopies(@TempDir Path temp) throws Exception {
		Path workDir = temp.resolve(".encoder");
		Path nativeDir = Files.createDirectories(workDir.resolve("native"));
		Path ephemeral = nativeDir.resolve("job1.mcrec");
		Files.writeString(ephemeral, "ephemeral");

		EncodeConfig ephemeralCfg = new EncodeConfig();
		ephemeralCfg.via.cacheDir = null;
		Job ephemeralJob = new Job("job1", ephemeral.toString(), "src.mcrec", temp.resolve("ep1").toString(), ephemeralCfg, null);
		WorkerPool.deleteTranslatedCopy(ephemeralJob, workDir);
		assertFalse(Files.exists(ephemeral), "Ephemeral copy under workDir/native must be deleted when via.cacheDir is null");

		Path shared = nativeDir.resolve("shared-hash.mcrec");
		Files.writeString(shared, "shared");
		EncodeConfig sharedCfg = new EncodeConfig();
		sharedCfg.via.cacheDir = nativeDir.toString();
		Job sharedJob = new Job("job2", shared.toString(), "src.mcrec", temp.resolve("ep2").toString(), sharedCfg, null);
		WorkerPool.deleteTranslatedCopy(sharedJob, workDir);
		assertTrue(Files.exists(shared), "Shared via.cacheDir file must NOT be deleted when a job finishes");
	}
}
