package mod.kelvinlby.opencrafter.encoder.pipeline;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import mod.kelvinlby.opencrafter.encoder.format.EncoderVersion;
import mod.kelvinlby.opencrafter.encoder.format.McrecHeader;
import mod.kelvinlby.opencrafter.encoder.format.Phase;
import mod.kelvinlby.opencrafter.encoder.format.Rec;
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
}
