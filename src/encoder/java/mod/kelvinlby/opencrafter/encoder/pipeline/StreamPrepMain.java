package mod.kelvinlby.opencrafter.encoder.pipeline;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import mod.kelvinlby.opencrafter.encoder.config.RenderDevice;
import mod.kelvinlby.opencrafter.encoder.config.ViaConfig;
import mod.kelvinlby.opencrafter.encoder.format.AtomicFiles;
import mod.kelvinlby.opencrafter.encoder.format.EncoderVersion;
import mod.kelvinlby.opencrafter.encoder.format.McrecHeader;
import mod.kelvinlby.opencrafter.encoder.format.Recording;
import mod.kelvinlby.opencrafter.encoder.format.RecordingClip;
import mod.kelvinlby.opencrafter.encoder.format.RecordingReader;
import mod.kelvinlby.opencrafter.encoder.translate.ProtocolNormalizer;
import mod.kelvinlby.opencrafter.encoder.translate.RecordingTranslator;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;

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
		String command = args[0];
		String[] rest = Arrays.copyOfRange(args, 1, args.length);
		try {
			Object result = execute(command, rest);
			String jsonOut = CliArgs.parse(rest, Set.of()).optional("--json-out", null);
			emit(result, jsonOut);
		} catch (IllegalArgumentException e) {
			System.err.println(e.getMessage());
			System.exit(2);
		}
	}

	static Object execute(String command, String[] rest) throws IOException {
		return switch (command) {
			case "resolve-device" -> resolveDevice(rest);
			case "list-devices" -> listDevices(rest);
			case "prepare-profile" -> prepareProfile(rest);
			case "scan" -> scan(rest);
			case "translate" -> translate(rest);
			default -> throw new IllegalArgumentException("Unknown subcommand: " + command);
		};
	}

	static void emit(Object result, String jsonOut) throws IOException {
		String json = GSON.toJson(result);
		if (jsonOut != null && !jsonOut.isBlank()) {
			Path target = Path.of(jsonOut).toAbsolutePath().normalize();
			Path parent = target.getParent();
			if (parent != null) {
				Files.createDirectories(parent);
			}
			Path tmp = Files.createTempFile(parent != null ? parent : Path.of("."), target.getFileName() + ".", ".tmp");
			try {
				Files.writeString(tmp, json + "\n");
				AtomicFiles.moveReplacing(tmp, target);
			} finally {
				Files.deleteIfExists(tmp);
			}
		} else {
			System.out.println(json);
		}
	}

	static JsonObject resolveDevice(String[] args) throws IOException {
		CliArgs cli = CliArgs.parse(args, Set.of());
		cli.requireOnly(Set.of("--gpu", "--json-out"));
		String gpu = cli.optional("--gpu", "cpu-auto");
		RenderDevice device = RenderDevice.resolve(gpu);
		RenderDevice.EnvPatch patch = device.envPatch();
		JsonObject setEnv = new JsonObject();
		for (Map.Entry<String, String> entry : patch.set().entrySet()) {
			setEnv.addProperty(entry.getKey(), entry.getValue());
		}
		JsonArray unsetEnv = new JsonArray();
		for (String key : patch.unset()) {
			unsetEnv.add(key);
		}
		JsonObject out = new JsonObject();
		out.addProperty("kind", device.kind());
		out.addProperty("pci", device.pci());
		out.addProperty("vendor", device.vendor());
		out.addProperty("node", device.node());
		out.addProperty("workerGpu", !device.pci().isEmpty() ? device.pci() : device.kind());
		out.addProperty("dataVersion", EncoderVersion.dataVersion());
		out.addProperty("nativeProtocol", EncoderVersion.protocolVersion());
		out.addProperty("minecraftVersion", EncoderVersion.minecraftVersion());
		out.add("env", setEnv);
		out.add("unset", unsetEnv);
		return out;
	}

	static JsonArray listDevices() throws IOException {
		return listDevices(new String[0]);
	}

	static JsonArray listDevices(String[] args) throws IOException {
		CliArgs cli = CliArgs.parse(args, Set.of());
		cli.requireOnly(Set.of("--json-out"));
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
		CliArgs cli = CliArgs.parse(args, Set.of());
		cli.requireOnly(Set.of("--profile", "--target", "--backend", "--data-version", "--json-out"));
		Path profile = Path.of(cli.require("--profile"));
		Path target = Path.of(cli.require("--target"));
		String backend = cli.optional("--backend", "profile");
		int dataVersion = cli.optionalInt("--data-version", EncoderVersion.dataVersion());
		WorkerProfile.prepare(profile, target, backend, dataVersion);
		JsonObject out = new JsonObject();
		out.addProperty("gameDir", target.toAbsolutePath().toString());
		out.addProperty("backend", backend);
		out.addProperty("dataVersion", dataVersion);
		return out;
	}

	static JsonArray scan(String[] args) throws IOException {
		CliArgs cli = CliArgs.parse(args, Set.of());
		cli.requireOnly(Set.of("--input", "--json-out"));
		List<Path> inputs = cli.allPaths("--input");
		if (inputs.isEmpty()) {
			throw new IllegalArgumentException("Need at least one --input <path>");
		}
		int nativeProtocol = EncoderVersion.protocolVersion();
		JsonArray items = new JsonArray();
		for (RecordingScanner.Input input : RecordingScanner.inputs(inputs)) {
			items.add(describeInput(input, nativeProtocol));
		}
		return items;
	}

	static JsonObject translate(String[] args) throws IOException {
		CliArgs cli = CliArgs.parse(args, Set.of());
		cli.requireOnly(Set.of("--input", "--output", "--work", "--via-enabled", "--max-failure-share", "--min-failure-allowance", "--json-out"));
		Path inputPath = Path.of(cli.require("--input"));
		Path outputPath = Path.of(cli.require("--output"));
		Path workDir = Path.of(cli.require("--work"));
		ViaConfig via = new ViaConfig();
		via.enabled = cli.optionalBoolean("--via-enabled", true);
		via.maxFailureShare = cli.optionalDouble("--max-failure-share", via.maxFailureShare);
		via.minFailureAllowance = cli.optionalInt("--min-failure-allowance", via.minFailureAllowance);
		via.validated();

		Recording recording = Recording.open(inputPath);
		RecordingTranslator.Translated res = RecordingTranslator.ensureNative(recording, outputPath, workDir, via);
		JsonObject out = new JsonObject();
		out.addProperty("playable", res.playable().toString());
		out.addProperty("translated", res.translated());
		if (res.translated()) {
			out.addProperty("cached", res.cached());
			if (res.result() != null) {
				out.addProperty("packetsIn", res.result().packetsIn());
				out.addProperty("failed", res.result().failed());
				out.add("warnings", GSON.toJsonTree(res.result().warnings()));
			}
		}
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
			JsonElement connEl = header.json().get("connectionId");
			if (connEl != null && !connEl.isJsonNull()) {
				row.addProperty("connectionId", connEl.getAsString());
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
}
