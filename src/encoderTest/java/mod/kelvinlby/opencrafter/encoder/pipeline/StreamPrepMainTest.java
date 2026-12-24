package mod.kelvinlby.opencrafter.encoder.pipeline;

import com.google.gson.JsonObject;
import net.minecraft.SharedConstants;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StreamPrepMainTest {
	@BeforeAll
	static void detectVersion() {
		SharedConstants.tryDetectVersion();
	}

	@Test
	void resolvesCpuDeviceEnv() throws Exception {
		JsonObject result = StreamPrepMain.resolveDevice(new String[]{"--gpu", "cpu"});
		assertEquals("cpu", result.get("kind").getAsString());
		JsonObject env = result.getAsJsonObject("env");
		assertEquals("true", env.get("LIBGL_ALWAYS_SOFTWARE").getAsString());
		assertEquals("llvmpipe", env.get("GALLIUM_DRIVER").getAsString());
	}

	@Test
	void preparesIsolatedWorkerProfile(@TempDir Path temp) throws Exception {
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
			"--backend", "opengl"
		});
		assertEquals(target.toAbsolutePath().toString(), result.get("gameDir").getAsString());
		assertTrue(Files.isSymbolicLink(target.resolve("mods")));
		assertFalse(Files.exists(target.resolve("saves")));
		String options = Files.readString(target.resolve("options.txt"));
		assertTrue(options.contains("fullscreen:false"));
		assertTrue(options.contains("preferredGraphicsBackend:\"opengl\""));
		assertTrue(options.contains("fov:0.5"));
	}
}
