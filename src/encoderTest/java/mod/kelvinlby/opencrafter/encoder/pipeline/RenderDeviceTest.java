package mod.kelvinlby.opencrafter.encoder.pipeline;

import mod.kelvinlby.opencrafter.encoder.config.EncodeConfig;
import mod.kelvinlby.opencrafter.encoder.config.RenderDevice;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RenderDeviceTest {
	private static final RenderDevice AMD = new RenderDevice("integrated", "0000:0c:00.0", "0x1002", "renderD129");
	private static final RenderDevice NVIDIA = new RenderDevice("discrete", "0000:01:00.0", "0x10de", "renderD128");

	@Test
	void selectsByKindOrPciRegardlessOfOrdering() {
		for (var devices : List.of(List.of(AMD, NVIDIA), List.of(NVIDIA, AMD))) {
			assertEquals(AMD, RenderDevice.select("integrated", devices));
			assertEquals(AMD, RenderDevice.select("igpu", devices));
			assertEquals(NVIDIA, RenderDevice.select("discrete", devices));
			assertEquals(AMD, RenderDevice.select(AMD.pci(), devices));
			assertEquals(AMD, RenderDevice.select("renderD129", devices));
			assertEquals(NVIDIA, RenderDevice.select("/dev/dri/renderD128", devices));
			assertEquals(NVIDIA, RenderDevice.select("cuda:0", devices));
			assertEquals(AMD, RenderDevice.select("cpu-auto", devices));
		}
		assertEquals(AMD, RenderDevice.select("0", List.of(AMD, NVIDIA)));
		assertEquals(NVIDIA, RenderDevice.select("gpu:1", List.of(AMD, NVIDIA)));
		assertEquals("cpu", RenderDevice.select("cpu-auto", List.of(NVIDIA)).kind());
		assertEquals("cpu", RenderDevice.select("cpu-auto", List.of()).kind());
		assertThrows(IllegalArgumentException.class, () -> RenderDevice.select("integrated", List.of(NVIDIA)));
	}

	@Test
	void explicitSelectionOverridesInheritedDriverHints() throws IOException {
		var env = new HashMap<>(Map.of("LIBGL_ALWAYS_SOFTWARE", "1", "SDL_HINT_EGL_DEVICE", "9", "__NV_PRIME_RENDER_OFFLOAD", "1"));
		AMD.configure(env);
		assertEquals("pci-0000_0c_00_0", env.get("DRI_PRIME"));
		assertFalse(env.containsKey("LIBGL_ALWAYS_SOFTWARE"));
		assertFalse(env.containsKey("__NV_PRIME_RENDER_OFFLOAD"));
		assertFalse(env.containsKey("SDL_HINT_EGL_DEVICE"));
		assertEquals("libx265", VideoEncoders.resolve(new EncodeConfig(), AMD).rgb.encoder);
		assertThrows(IOException.class, () -> AMD.verify("llvmpipe", "CPU"));
		NVIDIA.configure(env);
		assertFalse(env.containsKey("DRI_PRIME"));
		assertEquals("nvidia", env.get("__GLX_VENDOR_LIBRARY_NAME"));
	}

	@Test
	void envPatchProducesDeclarativeSetAndUnset() throws IOException {
		RenderDevice.EnvPatch autoPatch = RenderDevice.resolve("auto").envPatch();
		assertTrue(autoPatch.set().isEmpty());
		assertTrue(autoPatch.unset().isEmpty());

		RenderDevice.EnvPatch cpuPatch = RenderDevice.resolve("cpu").envPatch();
		assertEquals("true", cpuPatch.set().get("LIBGL_ALWAYS_SOFTWARE"));
		assertEquals("llvmpipe", cpuPatch.set().get("GALLIUM_DRIVER"));
		assertTrue(cpuPatch.unset().contains("DRI_PRIME"));
		assertFalse(cpuPatch.unset().contains("LIBGL_ALWAYS_SOFTWARE"));

		RenderDevice.EnvPatch amdPatch = AMD.envPatch();
		assertEquals("pci-0000_0c_00_0", amdPatch.set().get("DRI_PRIME"));
		assertEquals("1", amdPatch.set().get("MESA_VK_DEVICE_SELECT_FORCE_DEFAULT_DEVICE"));
		assertTrue(amdPatch.unset().contains("LIBGL_ALWAYS_SOFTWARE"));
		assertTrue(amdPatch.unset().contains("__GLX_VENDOR_LIBRARY_NAME"));
	}

	@Test
	void cpuUsesSoftwareForRenderingAndEncoding() throws IOException {
		var env = new HashMap<String, String>();
		RenderDevice cpu = RenderDevice.resolve("cpu");
		cpu.configure(env);
		assertEquals("true", env.get("LIBGL_ALWAYS_SOFTWARE"));
		assertEquals("llvmpipe", env.get("GALLIUM_DRIVER"));
		cpu.verify("llvmpipe", "OTHER");
		assertThrows(IOException.class, () -> cpu.verify("NVIDIA", "DISCRETE"));
		var config = new EncodeConfig();
		assertEquals("libx265", VideoEncoders.resolve(config, cpu).rgb.encoder);
		config.rgb.encoder = "hevc_nvenc";
		assertThrows(IllegalArgumentException.class, () -> VideoEncoders.resolve(config, cpu));
	}

	@Test
	void workerOverridesAreLocalAndSurviveAFreshProfile(@TempDir Path dir) throws IOException {
		Path profile = dir.resolve("profile");
		Path worker = dir.resolve("worker");
		// Non-existent explicit profile fails fast instead of silently creating an empty directory.
		assertThrows(IOException.class, () -> WorkerProfile.prepare(profile, worker, "vulkan"));

		// Null profile creates a fresh isolated worker directory cleanly.
		WorkerProfile.prepare(null, worker, "vulkan");
		List<String> fresh = Files.readAllLines(worker.resolve("options.txt"));
		assertTrue(fresh.contains("onboardAccessibility:false"));
		assertTrue(fresh.contains("preferredGraphicsBackend:\"vulkan\""));
		assertTrue(fresh.stream().anyMatch(line -> line.startsWith("version:")));

		Files.createDirectory(profile);
		String original = "fullscreen:true\noverrideWidth:1024\npreferredGraphicsBackend:\"opengl\"\n";
		Files.writeString(profile.resolve("options.txt"), original);
		WorkerProfile.prepare(profile, worker, "profile");
		String copy = Files.readString(worker.resolve("options.txt"));
		assertTrue(copy.contains("fullscreen:false"));
		assertTrue(copy.contains("preferredGraphicsBackend:\"opengl\""));
		assertFalse(copy.contains("overrideWidth:"));
		assertEquals(original, Files.readString(profile.resolve("options.txt")));
	}

	@Test
	void workerProfileSkipsAuthAndRuntimeDirsAndSurvivesBrokenSymlinks(@TempDir Path dir) throws IOException {
		Path profile = Files.createDirectory(dir.resolve("profile"));
		Files.writeString(profile.resolve("options.txt"), "fov:0.6\n");
		Files.createDirectories(profile.resolve("config"));
		Files.writeString(profile.resolve("config/mod.json"), "{\"ok\":true}");
		// Auth & account files must never be copied
		for (String auth : List.of("launcher_accounts.json", "launcher_profiles.json", "usercache.json",
			"realms_persistence.json", "usernamecache.json")) {
			Files.writeString(profile.resolve(auth), "secret");
		}
		// Heavy runtime dirs must never be copied
		for (String heavy : List.of("assets", "libraries", "versions", "runtime", "natives", ".fabric",
			".mixin.out", "replay_recordings", "schematics", "backups", "webcache2")) {
			Path sub = Files.createDirectory(profile.resolve(heavy));
			Files.writeString(sub.resolve("data.bin"), "heavy");
		}
		// Dangling symlinks (top-level and nested) must be skipped safely without throwing
		Files.createSymbolicLink(profile.resolve("broken-top.txt"), dir.resolve("does-not-exist-1"));
		Files.createSymbolicLink(profile.resolve("config/broken-nested.txt"), dir.resolve("does-not-exist-2"));

		Path worker = dir.resolve("worker");
		WorkerProfile.prepare(profile, worker, "profile");

		assertTrue(Files.isRegularFile(worker.resolve("config/mod.json")));
		assertFalse(Files.exists(worker.resolve("launcher_accounts.json")));
		assertFalse(Files.exists(worker.resolve("usercache.json")));
		assertFalse(Files.exists(worker.resolve("assets")));
		assertFalse(Files.exists(worker.resolve("libraries")));
		assertFalse(Files.exists(worker.resolve(".fabric")));
		assertFalse(Files.exists(worker.resolve("replay_recordings")));
		assertFalse(Files.exists(worker.resolve("broken-top.txt"), java.nio.file.LinkOption.NOFOLLOW_LINKS));
		assertFalse(Files.exists(worker.resolve("config/broken-nested.txt"), java.nio.file.LinkOption.NOFOLLOW_LINKS));
	}

	@Test
	void fallbackOnlyForMissingHeadlessSurface() {
		assertTrue(WorkerPool.needsVirtualDisplay("Failed to create window surface: VK_EXT_headless_surface extension is not enabled"));
		assertFalse(WorkerPool.needsVirtualDisplay("VK_EXT_headless_surface (I)"));
	}

	@Test
	void commandLineOverridesConfigRegardlessOfOrder(@TempDir Path dir) throws IOException {
		Path config = Files.writeString(dir.resolve("profile.json"), "{\"gpu\":\"cpu\",\"backend\":\"opengl\"}");
		var options = EncodeOptions.parse(new String[]{"--launch=launch", "--input=input", "--output=out",
			"--gpu=integrated", "--config", config.toString(), "--backend=Vulkan"});
		assertEquals("integrated", options.config().gpu);
		assertEquals("vulkan", options.config().backend);
	}
}
