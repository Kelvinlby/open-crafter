package mod.kelvinlby.opencrafter.encoder.pipeline;

import net.minecraft.SharedConstants;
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
		SharedConstants.tryDetectVersion();
		Path profile = dir.resolve("profile");
		Path worker = dir.resolve("worker");
		WorkerProfile.prepare(profile, worker, "vulkan");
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
