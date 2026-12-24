package mod.kelvinlby.opencrafter.encoder.pipeline;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import mod.kelvinlby.opencrafter.encoder.format.McrecHeader;
import mod.kelvinlby.opencrafter.encoder.format.Recording;
import mod.kelvinlby.opencrafter.encoder.format.RecordingClip;
import mod.kelvinlby.opencrafter.encoder.format.RecordingReader;
import mod.kelvinlby.opencrafter.encoder.translate.ProtocolNormalizer;
import mod.kelvinlby.opencrafter.encoder.translate.ViaRuntime;
import net.minecraft.SharedConstants;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Lightweight CLI invoked directly by the Python on-the-fly replay client (using the worker
 * classpath, no Gradle needed) to reuse the encoder's exact device selection, profile preparation,
 * recording scanning and ViaVersion protocol translation logic.
 */
public final class StreamPrepMain {
	private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

	private StreamPrepMain() {
	}

	public static void main(String[] args) throws Exception {
		if (args.length == 0) {
			System.err.println("Usage: StreamPrepMain <resolve-device|list-devices|prepare-profile|scan|translate> [options]");
			System.exit(2);
			return;
		}
		SharedConstants.tryDetectVersion();
		String command = args[0];
		String[] rest = java.util.Arrays.copyOfRange(args, 1, args.length);
		try {
			Object result = switch (command) {
				case "resolve-device" -> resolveDevice(rest);
				case "list-devices" -> listDevices();
				case "prepare-profile" -> prepareProfile(rest);
				case "scan" -> scan(rest);
				case "translate" -> translate(rest);
				default -> throw new IllegalArgumentException("Unknown subcommand: " + command);
			};
			System.out.println(GSON.toJson(result));
		} catch (IllegalArgumentException e) {
			System.err.println(e.getMessage());
			System.exit(2);
		}
	}

	static JsonObject resolveDevice(String[] args) throws IOException {
		String gpu = option(args, "--gpu", "cpu-auto");
		RenderDevice device = RenderDevice.resolve(gpu);
		Map<String, String> env = new LinkedHashMap<>();
		List<String> tracked = List.of(
			"DRI_PRIME", "MESA_VK_DEVICE_SELECT", "MESA_VK_DEVICE_SELECT_FORCE_DEFAULT_DEVICE",
			"VK_ICD_FILENAMES", "VK_DRIVER_FILES", "VK_ADD_DRIVER_FILES",
			"LIBGL_ALWAYS_SOFTWARE", "MESA_LOADER_DRIVER_OVERRIDE", "GALLIUM_DRIVER", "SDL_HINT_EGL_DEVICE",
			"__EGL_VENDOR_LIBRARY_DIRS", "__EGL_VENDOR_LIBRARY_FILENAMES", "__NV_PRIME_RENDER_OFFLOAD", "__GLX_VENDOR_LIBRARY_NAME");
		for (String key : tracked) {
			env.put(key, "__SENTINEL__");
		}
		device.configure(env);
		JsonObject setEnv = new JsonObject();
		JsonArray unsetEnv = new JsonArray();
		for (String key : tracked) {
			String value = env.get(key);
			if (value == null) {
				unsetEnv.add(key);
			} else if (!value.equals("__SENTINEL__")) {
				setEnv.addProperty(key, value);
			}
		}
		for (Map.Entry<String, String> entry : env.entrySet()) {
			if (!tracked.contains(entry.getKey())) {
				setEnv.addProperty(entry.getKey(), entry.getValue());
			}
		}
		JsonObject out = new JsonObject();
		out.addProperty("kind", device.kind());
		out.addProperty("pci", device.pci());
		out.addProperty("vendor", device.vendor());
		out.addProperty("node", device.node());
		out.addProperty("workerGpu", !device.pci().isEmpty() ? device.pci() : device.kind());
		out.addProperty("dataVersion", SharedConstants.getCurrentVersion().dataVersion().version());
		out.add("env", setEnv);
		out.add("unset", unsetEnv);
		return out;
	}

	static JsonArray listDevices() throws IOException {
		JsonArray out = new JsonArray();
		for (RenderDevice device : RenderDevice.available()) {
			JsonObject item = new JsonObject();
			item.addProperty("kind", device.kind());
			item.addProperty("pci", device.pci());
			item.addProperty("vendor", device.vendor());
			item.addProperty("node", device.node());
			out.add(item);
		}
		return out;
	}

	static JsonObject prepareProfile(String[] args) throws IOException {
		Path profile = Path.of(requireOption(args, "--profile"));
		Path target = Path.of(requireOption(args, "--target"));
		String backend = option(args, "--backend", "profile");
		WorkerProfile.prepare(profile, target, backend);
		JsonObject out = new JsonObject();
		out.addProperty("gameDir", target.toAbsolutePath().toString());
		out.addProperty("backend", backend);
		return out;
	}

	static JsonArray scan(String[] args) throws IOException {
		List<Path> inputs = multiOption(args, "--input");
		if (inputs.isEmpty()) {
			throw new IllegalArgumentException("Need at least one --input <path>");
		}
		int nativeProtocol = SharedConstants.getProtocolVersion();
		JsonArray items = new JsonArray();
		for (RecordingScanner.Input input : RecordingScanner.inputs(inputs)) {
			items.add(describeInput(input, nativeProtocol));
		}
		return items;
	}

	static JsonObject translate(String[] args) throws IOException {
		Path inputPath = Path.of(requireOption(args, "--input"));
		Path outputPath = Path.of(requireOption(args, "--output"));
		Path workDir = Path.of(requireOption(args, "--work"));
		int nativeProtocol = SharedConstants.getProtocolVersion();
		Recording recording = Recording.open(inputPath);
		McrecHeader header;
		try (RecordingReader reader = recording.reader()) {
			header = reader.header();
		}
		JsonObject out = new JsonObject();
		if (!ProtocolNormalizer.needsTranslation(header, nativeProtocol)) {
			out.addProperty("playable", recording.path().toAbsolutePath().toString());
			out.addProperty("translated", false);
			return out;
		}
		if (Files.isRegularFile(outputPath) && Files.getLastModifiedTime(outputPath).compareTo(Files.getLastModifiedTime(recording.path())) > 0) {
			out.addProperty("playable", outputPath.toAbsolutePath().toString());
			out.addProperty("translated", true);
			out.addProperty("cached", true);
			return out;
		}
		Files.createDirectories(outputPath.toAbsolutePath().getParent());
		ViaRuntime.ensureStarted(workDir);
		ProtocolNormalizer.Result result = ProtocolNormalizer.normalize(recording, outputPath, nativeProtocol,
			SharedConstants.getCurrentVersion().name());
		out.addProperty("playable", outputPath.toAbsolutePath().toString());
		out.addProperty("translated", true);
		out.addProperty("cached", false);
		out.addProperty("packetsIn", result.packetsIn());
		out.addProperty("failed", result.failed());
		out.add("warnings", GSON.toJsonTree(result.warnings()));
		return out;
	}

	private static JsonObject describeInput(RecordingScanner.Input input, int nativeProtocol) throws IOException {
		JsonObject row = new JsonObject();
		Path path = input.path().toAbsolutePath().normalize();
		row.addProperty("name", input.name());
		row.addProperty("path", path.toString());
		RecordingClip clip = input.clip();
		if (clip != null) {
			row.add("clip", GSON.toJsonTree(clip));
		}
		try {
			Recording recording = Recording.open(path);
			McrecHeader header;
			try (RecordingReader reader = recording.reader()) {
				header = reader.header();
			}
			row.addProperty("protocolVersion", header.protocolVersion());
			row.addProperty("minecraftVersion", header.minecraftVersion());
			row.addProperty("playerName", header.playerName());
			row.addProperty("needsTranslation", ProtocolNormalizer.needsTranslation(header, nativeProtocol));
			if (header.json().has("connectionId")) {
				row.addProperty("connectionId", header.json().get("connectionId").getAsString());
			}
			if (clip != null) {
				row.addProperty("durationSeconds", (clip.endMicros() - clip.startMicros()) / 1e6);
			} else {
				var dur = recording.durationMillis(header);
				if (dur.isPresent()) {
					row.addProperty("durationSeconds", dur.getAsLong() / 1000.0);
				}
			}
		} catch (IOException | RuntimeException e) {
			row.addProperty("error", e.getMessage());
		}
		return row;
	}

	private static String requireOption(String[] args, String flag) {
		String value = option(args, flag, null);
		if (value == null) {
			throw new IllegalArgumentException("Missing required option " + flag);
		}
		return value;
	}

	private static String option(String[] args, String flag, String fallback) {
		for (int i = 0; i < args.length; i++) {
			if (args[i].equals(flag) && i + 1 < args.length) {
				return args[i + 1];
			}
			if (args[i].startsWith(flag + "=")) {
				return args[i].substring(flag.length() + 1);
			}
		}
		return fallback;
	}

	private static List<Path> multiOption(String[] args, String flag) {
		List<Path> values = new ArrayList<>();
		for (int i = 0; i < args.length; i++) {
			if (args[i].equals(flag) && i + 1 < args.length) {
				values.add(Path.of(args[++i]));
			} else if (args[i].startsWith(flag + "=")) {
				values.add(Path.of(args[i].substring(flag.length() + 1)));
			}
		}
		return values;
	}
}
