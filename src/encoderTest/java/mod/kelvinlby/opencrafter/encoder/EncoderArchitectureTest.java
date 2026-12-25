package mod.kelvinlby.opencrafter.encoder;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Automated architectural guardrails for {@code src/encoder}:
 * <ul>
 *   <li>Strict acyclic layer dependencies (lower layers never import {@code pipeline}, {@code client}, or {@code preprocess}).</li>
 *   <li>Zero {@code net.minecraft.*} or {@code com.mojang.*} imports in {@code format}, {@code config},
 *       {@code translate}, {@code quality}, {@code output}, and {@code pipeline}.</li>
 *   <li>Only {@code mod.kelvinlby.opencrafter.api.*} may be imported from {@code src/main}.</li>
 * </ul>
 */
class EncoderArchitectureTest {
	private static final String BASE_PKG = "mod.kelvinlby.opencrafter.encoder";
	private static final Pattern IMPORT_PATTERN = Pattern.compile("^\\s*import\\s+(?:static\\s+)?([\\w.]+)\\s*;", Pattern.MULTILINE);

	private static final Map<String, Set<String>> ALLOWED_DEPS = Map.ofEntries(
		Map.entry("root", Set.of("root")),
		Map.entry("format", Set.of("root", "format")),
		Map.entry("config", Set.of("root", "format", "config")),
		Map.entry("translate", Set.of("root", "format", "config", "translate")),
		Map.entry("quality", Set.of("root", "format", "config", "translate", "quality")),
		Map.entry("cut", Set.of("root", "format", "config", "translate", "cut")),
		Map.entry("output", Set.of("root", "format", "config", "output")),
		Map.entry("preprocess", Set.of("root", "format", "config", "preprocess")),
		Map.entry("client", Set.of("root", "format", "config", "output", "preprocess", "mixin", "client")),
		Map.entry("mixin", Set.of("root", "client", "mixin")),
		Map.entry("pipeline", Set.of("root", "format", "config", "translate", "quality", "pipeline"))
	);

	private static final Set<String> NO_MINECRAFT_LAYERS = Set.of(
		"root", "format", "config", "translate", "quality", "cut", "output", "pipeline"
	);

	@Test
	void enforcesAcyclicLayerDependenciesAndMinecraftIsolation() throws IOException {
		Path encoderRoot = locateEncoderJavaRoot();
		List<String> violations = new ArrayList<>();
		int fileCount = 0;

		try (Stream<Path> stream = Files.walk(encoderRoot)) {
			List<Path> files = stream.filter(p -> p.toString().endsWith(".java")).sorted().toList();
			for (Path file : files) {
				fileCount++;
				String rel = encoderRoot.relativize(file).toString().replace('\\', '/');
				String layer = layerOf(rel);
				Set<String> allowed = ALLOWED_DEPS.get(layer);
				if (allowed == null) {
					violations.add(rel + ": belongs to unknown layer '" + layer + "'");
					continue;
				}
				String source = Files.readString(file);
				Matcher m = IMPORT_PATTERN.matcher(source);
				while (m.find()) {
					String target = m.group(1);
					if (target.startsWith(BASE_PKG + ".")) {
						String targetLayer = layerOfImport(target);
						if (!allowed.contains(targetLayer)) {
							violations.add(rel + " (" + layer + ") illegally imports " + target + " (" + targetLayer + ")");
						}
					} else if (target.startsWith("mod.kelvinlby.opencrafter.") && !target.startsWith("mod.kelvinlby.opencrafter.api.")) {
						violations.add(rel + " illegally imports non-API mod class " + target);
					}
					if (NO_MINECRAFT_LAYERS.contains(layer)
						&& (target.startsWith("net.minecraft.") || target.startsWith("com.mojang."))) {
						violations.add(rel + " (" + layer + ") must not import Minecraft class " + target);
					}
				}
			}
		}

		assertTrue(fileCount > 30, "Expected to inspect encoder source files, found only " + fileCount);
		assertTrue(violations.isEmpty(), "Architecture violations:\n  " + String.join("\n  ", violations));
	}

	private static Path locateEncoderJavaRoot() {
		Path cwd = Path.of("").toAbsolutePath().normalize();
		for (Path dir = cwd; dir != null; dir = dir.getParent()) {
			Path candidate = dir.resolve("src/encoder/java/mod/kelvinlby/opencrafter/encoder");
			if (Files.isDirectory(candidate)) {
				return candidate;
			}
		}
		throw new IllegalStateException("Could not locate src/encoder/java from " + cwd);
	}

	private static String layerOf(String relPath) {
		int slash = relPath.indexOf('/');
		return slash < 0 ? "root" : relPath.substring(0, slash);
	}

	private static String layerOfImport(String imported) {
		String rest = imported.substring(BASE_PKG.length() + 1);
		int dot = rest.indexOf('.');
		if (dot < 0) {
			return "root";
		}
		String first = rest.substring(0, dot);
		return Character.isUpperCase(first.charAt(0)) ? "root" : first;
	}
}
