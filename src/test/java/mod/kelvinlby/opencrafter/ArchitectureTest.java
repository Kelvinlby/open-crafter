package mod.kelvinlby.opencrafter;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Source-level architecture checks enforcing layer boundaries, backend/shader neutrality,
 * virtual-clock discipline, mixin/dedicated-server integrity, and acyclic package graphs.
 */
class ArchitectureTest {
	private static final String BASE_PACKAGE = "mod.kelvinlby.opencrafter";
	private static final Path PROJECT_DIR = Path.of(System.getProperty("opencrafter.projectDir", "."));
	private static final Path MAIN_JAVA = PROJECT_DIR.resolve("src/main/java");
	private static final Path MAIN_RESOURCES = PROJECT_DIR.resolve("src/main/resources");
	private static final Pattern PACKAGE_DECL = Pattern.compile("^package\\s+([\\w.]+);", Pattern.MULTILINE);
	private static final Pattern IMPORT_DECL = Pattern.compile("^import\\s+(?:static\\s+)?([\\w.*]+);", Pattern.MULTILINE);
	private static final Pattern NANO_TIME_CALL = Pattern.compile("\\bSystem\\s*\\.\\s*nanoTime\\s*\\(");

	private record SourceFile(Path path, String packageName, String content, List<String> imports) {
		String className() {
			String fileName = path.getFileName().toString();
			return packageName + "." + fileName.substring(0, fileName.length() - ".java".length());
		}
	}

	@Test
	void lowerLayersHaveZeroMinecraftFabricOrLwjglImports() throws IOException {
		List<String> violations = new ArrayList<>();
		for (SourceFile file : loadMainSources()) {
			if (!isLowerLayer(file.packageName())) {
				continue;
			}
			for (String imp : file.imports()) {
				if (isGameOrBackendImport(imp)) {
					violations.add(file.path() + " imports " + imp);
				}
			}
		}
		assertTrue(violations.isEmpty(), "Lower layers (api/core/transport) must not import MC/Fabric/LWJGL:\n" + String.join("\n", violations));
	}

	@Test
	void layerDependenciesOnlyFlowDownward() throws IOException {
		List<String> violations = new ArrayList<>();
		for (SourceFile file : loadMainSources()) {
			String pkg = file.packageName();
			for (String imp : file.imports()) {
				if (isInSubtree(pkg, BASE_PACKAGE + ".core")
					&& (isInSubtree(imp, BASE_PACKAGE + ".api")
						|| isInSubtree(imp, BASE_PACKAGE + ".transport")
						|| isInSubtree(imp, BASE_PACKAGE + ".client")
						|| isInSubtree(imp, BASE_PACKAGE + ".mixin"))) {
					violations.add(file.path() + " -> " + imp);
				} else if (isInSubtree(pkg, BASE_PACKAGE + ".api")
					&& (isInSubtree(imp, BASE_PACKAGE + ".transport")
						|| isInSubtree(imp, BASE_PACKAGE + ".client")
						|| isInSubtree(imp, BASE_PACKAGE + ".mixin"))) {
					violations.add(file.path() + " -> " + imp);
				} else if (isInSubtree(pkg, BASE_PACKAGE + ".transport")
					&& (isInSubtree(imp, BASE_PACKAGE + ".client")
						|| isInSubtree(imp, BASE_PACKAGE + ".mixin"))) {
					violations.add(file.path() + " -> " + imp);
				}
			}
		}
		assertTrue(violations.isEmpty(), "Layer dependency violations:\n" + String.join("\n", violations));
	}

	@Test
	void mainModNeverImportsEncoderOrEncoderOnlyDependencies() throws IOException {
		List<String> forbiddenPrefixes = List.of(
			BASE_PACKAGE + ".encoder.",
			"com.viaversion.",
			"net.raphimc.vialoader.",
			"com.github.luben.zstd."
		);
		List<String> violations = new ArrayList<>();
		for (SourceFile file : loadMainSources()) {
			for (String imp : file.imports()) {
				for (String prefix : forbiddenPrefixes) {
					if (imp.startsWith(prefix)) {
						violations.add(file.path() + " imports " + imp);
					}
				}
			}
		}
		assertTrue(violations.isEmpty(), "src/main must stay isolated from encoder dependencies:\n" + String.join("\n", violations));
	}

	@Test
	void zeroRawOpenGlOrVulkanImports() throws IOException {
		List<String> violations = new ArrayList<>();
		for (SourceFile file : loadMainSources()) {
			for (String imp : file.imports()) {
				if (imp.startsWith("org.lwjgl.opengl.") || imp.startsWith("org.lwjgl.vulkan.")) {
					violations.add(file.path() + " imports " + imp);
				}
			}
		}
		assertTrue(violations.isEmpty(), "Never call raw OpenGL or Vulkan LWJGL APIs directly:\n" + String.join("\n", violations));
	}

	@Test
	void clientAndMixinUseVirtualClockInsteadOfSystemNanoTime() throws IOException {
		List<String> violations = new ArrayList<>();
		for (SourceFile file : loadMainSources()) {
			if (!isInSubtree(file.packageName(), BASE_PACKAGE + ".client")
				&& !isInSubtree(file.packageName(), BASE_PACKAGE + ".mixin")) {
				continue;
			}
			String codeOnly = stripComments(file.content());
			if (NANO_TIME_CALL.matcher(codeOnly).find()) {
				violations.add(file.path().toString());
			}
		}
		assertTrue(violations.isEmpty(), "Use Util.getNanos() instead of System.nanoTime() in client/mixin:\n" + String.join("\n", violations));
	}

	@Test
	void mixinsAreClientOnlyNonEmptyAndMatchDisk() throws IOException {
		JsonObject fabricMod = JsonParser.parseString(Files.readString(MAIN_RESOURCES.resolve("fabric.mod.json"))).getAsJsonObject();
		JsonArray mixins = fabricMod.getAsJsonArray("mixins");
		assertFalse(mixins.isEmpty(), "fabric.mod.json must list mixin configs");

		Set<String> registeredConfigs = new TreeSet<>();
		Set<String> declaredClasses = new TreeSet<>();
		for (JsonElement element : mixins) {
			assertTrue(element.isJsonObject(), "Every mixin entry in fabric.mod.json must specify environment: " + element);
			JsonObject entry = element.getAsJsonObject();
			assertEquals("client", entry.get("environment").getAsString(), "Mixin entry must be client-only: " + entry);
			String configName = entry.get("config").getAsString();
			assertTrue(registeredConfigs.add(configName), "Duplicate mixin config in fabric.mod.json: " + configName);

			Path configFile = MAIN_RESOURCES.resolve(configName);
			assertTrue(Files.exists(configFile), "Missing mixin config file: " + configName);

			JsonObject config = JsonParser.parseString(Files.readString(configFile)).getAsJsonObject();
			String pkg = config.get("package").getAsString();
			JsonArray clientMixins = config.getAsJsonArray("client");
			assertTrue(clientMixins != null && !clientMixins.isEmpty(), "Mixin config must have a non-empty 'client' list: " + configName);
			JsonArray commonMixins = config.getAsJsonArray("mixins");
			assertTrue(commonMixins == null || commonMixins.isEmpty(), "Common 'mixins' list must be absent/empty for client-only mod: " + configName);

			for (JsonElement mixinClass : clientMixins) {
				String fullClass = pkg + "." + mixinClass.getAsString();
				assertTrue(declaredClasses.add(fullClass), "Duplicate mixin class declared: " + fullClass);
			}
			if (config.has("plugin")) {
				declaredClasses.add(config.get("plugin").getAsString());
			}
		}

		Set<String> configsOnDisk = new TreeSet<>();
		try (Stream<Path> files = Files.list(MAIN_RESOURCES)) {
			files.map(p -> p.getFileName().toString())
				.filter(name -> name.endsWith(".mixins.json"))
				.forEach(configsOnDisk::add);
		}
		assertEquals(registeredConfigs, configsOnDisk, "Mixin JSON files on disk must exactly match fabric.mod.json");

		Set<String> mixinClassesOnDisk = new TreeSet<>();
		for (SourceFile file : loadMainSources()) {
			if (isInSubtree(file.packageName(), BASE_PACKAGE + ".mixin")) {
				mixinClassesOnDisk.add(file.className());
			}
		}
		assertEquals(declaredClasses, mixinClassesOnDisk, "Mixin classes on disk must exactly match mixin JSON configs");
	}

	@Test
	void commonEntrypointIsDedicatedServerSafe() throws IOException {
		Path openCrafterPath = MAIN_JAVA.resolve("mod/kelvinlby/opencrafter/OpenCrafter.java");
		SourceFile openCrafter = parseSource(openCrafterPath);
		for (String imp : openCrafter.imports()) {
			assertFalse(isInSubtree(imp, BASE_PACKAGE + ".client"), "OpenCrafter must not import client class: " + imp);
			assertFalse(imp.startsWith("net.minecraft.client."), "OpenCrafter must not import MC client class: " + imp);
			assertFalse(imp.startsWith("com.mojang.blaze3d."), "OpenCrafter must not import Blaze3D class: " + imp);
			assertFalse(imp.equals("net.fabricmc.api.ClientModInitializer"), "OpenCrafter must not import ClientModInitializer");
		}
	}

	@Test
	void featureModulesStayDecoupled() throws IOException {
		List<String> violations = new ArrayList<>();
		for (SourceFile file : loadMainSources()) {
			if (isInSubtree(file.packageName(), BASE_PACKAGE + ".client.inventoryview")) {
				for (String imp : file.imports()) {
					if (isInSubtree(imp, BASE_PACKAGE + ".client.handview")) {
						violations.add(file.path() + " -> " + imp);
					}
				}
			}
			if (isInSubtree(file.packageName(), BASE_PACKAGE + ".client.vision")) {
				for (String imp : file.imports()) {
					if (isInSubtree(imp, BASE_PACKAGE + ".client.input")) {
						violations.add(file.path() + " -> " + imp);
					}
				}
			}
		}
		assertTrue(violations.isEmpty(), "Unexpected cross-module coupling:\n" + String.join("\n", violations));
	}

	@Test
	void noPackageCyclesAcrossCoreTransportContactAndVision() throws IOException {
		List<SourceFile> sources = loadMainSources();
		Set<String> allPackages = new TreeSet<>();
		for (SourceFile file : sources) {
			allPackages.add(file.packageName());
		}

		// Fabric Mixin *Accessor / *Invoker interfaces live under mixin.* and are intentionally
		// referenced by client code while mixins delegate back into client hooks. Exclude only
		// those standard Fabric accessor/invoker edges when checking package cycles.
		Map<String, Set<String>> graph = new TreeMap<>();
		for (String pkg : allPackages) {
			graph.put(pkg, new TreeSet<>());
		}
		for (SourceFile file : sources) {
			String fromPkg = file.packageName();
			for (String imp : file.imports()) {
				if (isFabricAccessorOrInvokerImport(imp)) {
					continue;
				}
				String toPkg = resolvePackage(imp, allPackages);
				if (toPkg != null && !toPkg.equals(fromPkg)) {
					graph.get(fromPkg).add(toPkg);
				}
			}
		}

		List<String> checkedPrefixes = List.of(
			BASE_PACKAGE + ".core",
			BASE_PACKAGE + ".transport",
			BASE_PACKAGE + ".client.contact",
			BASE_PACKAGE + ".client.vision",
			BASE_PACKAGE + ".client.handview",
			BASE_PACKAGE + ".client.input",
			BASE_PACKAGE + ".client.inventoryview",
			BASE_PACKAGE + ".client.worldblock"
		);

		List<List<String>> cycles = findCycles(graph).stream()
			.filter(scc -> scc.stream().anyMatch(pkg -> checkedPrefixes.stream().anyMatch(prefix -> isInSubtree(pkg, prefix))))
			.toList();
		assertTrue(cycles.isEmpty(), "Package cycles detected (excluding Fabric *Accessor/*Invoker edges): " + cycles);
	}

	private static boolean isLowerLayer(String pkg) {
		return isInSubtree(pkg, BASE_PACKAGE + ".api")
			|| isInSubtree(pkg, BASE_PACKAGE + ".core")
			|| isInSubtree(pkg, BASE_PACKAGE + ".transport");
	}

	private static boolean isGameOrBackendImport(String imp) {
		return imp.startsWith("net.minecraft.")
			|| imp.startsWith("com.mojang.")
			|| imp.startsWith("net.fabricmc.")
			|| imp.startsWith("org.lwjgl.");
	}

	private static boolean isFabricAccessorOrInvokerImport(String imp) {
		if (!isInSubtree(imp, BASE_PACKAGE + ".mixin")) {
			return false;
		}
		int lastDot = imp.lastIndexOf('.');
		String simple = lastDot >= 0 ? imp.substring(lastDot + 1) : imp;
		return simple.endsWith("Accessor") || simple.endsWith("Invoker");
	}

	private static boolean isInSubtree(String name, String prefix) {
		return name.equals(prefix) || name.startsWith(prefix + ".");
	}

	private static String resolvePackage(String imp, Set<String> knownPackages) {
		String best = null;
		for (String candidate : knownPackages) {
			if (imp.startsWith(candidate + ".") && (best == null || candidate.length() > best.length())) {
				best = candidate;
			}
		}
		return best;
	}

	private static List<SourceFile> loadMainSources() throws IOException {
		List<SourceFile> result = new ArrayList<>();
		try (Stream<Path> walk = Files.walk(MAIN_JAVA)) {
			List<Path> files = walk.filter(p -> p.toString().endsWith(".java")).sorted().toList();
			for (Path path : files) {
				result.add(parseSource(path));
			}
		}
		return result;
	}

	private static SourceFile parseSource(Path path) throws IOException {
		String content = Files.readString(path);
		Matcher pkgMatcher = PACKAGE_DECL.matcher(content);
		assertTrue(pkgMatcher.find(), "Missing package declaration in " + path);
		String pkg = pkgMatcher.group(1);
		List<String> imports = new ArrayList<>();
		Matcher impMatcher = IMPORT_DECL.matcher(content);
		while (impMatcher.find()) {
			imports.add(impMatcher.group(1));
		}
		return new SourceFile(path, pkg, content, imports);
	}

	private static String stripComments(String source) {
		String withoutBlock = source.replaceAll("(?s)/\\*.*?\\*/", "");
		return withoutBlock.replaceAll("//.*", "");
	}

	/** Tarjan's strongly connected components algorithm, returning all SCCs of size > 1. */
	private static List<List<String>> findCycles(Map<String, Set<String>> graph) {
		Map<String, Integer> indices = new HashMap<>();
		Map<String, Integer> lowlink = new HashMap<>();
		Deque<String> stack = new ArrayDeque<>();
		Set<String> onStack = new HashSet<>();
		List<List<String>> cycles = new ArrayList<>();
		int[] nextIndex = {0};

		for (String node : graph.keySet()) {
			if (!indices.containsKey(node)) {
				strongConnect(node, graph, indices, lowlink, stack, onStack, cycles, nextIndex);
			}
		}
		return cycles;
	}

	private static void strongConnect(String v, Map<String, Set<String>> graph, Map<String, Integer> indices,
		Map<String, Integer> lowlink, Deque<String> stack, Set<String> onStack, List<List<String>> cycles, int[] nextIndex) {
		int index = nextIndex[0]++;
		indices.put(v, index);
		lowlink.put(v, index);
		stack.push(v);
		onStack.add(v);

		for (String w : graph.getOrDefault(v, Set.of())) {
			if (!indices.containsKey(w)) {
				strongConnect(w, graph, indices, lowlink, stack, onStack, cycles, nextIndex);
				lowlink.put(v, Math.min(lowlink.get(v), lowlink.get(w)));
			} else if (onStack.contains(w)) {
				lowlink.put(v, Math.min(lowlink.get(v), indices.get(w)));
			}
		}

		if (lowlink.get(v).equals(indices.get(v))) {
			List<String> component = new ArrayList<>();
			while (true) {
				String w = stack.pop();
				onStack.remove(w);
				component.add(w);
				if (w.equals(v)) {
					break;
				}
			}
			if (component.size() > 1) {
				Collections.sort(component);
				cycles.add(component);
			}
		}
	}
}
