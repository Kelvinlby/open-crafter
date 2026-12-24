package mod.kelvinlby.opencrafter.encoder.config;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;

/** Linux worker device selection. Render nodes are independent of the monitor and the desktop session. */
public record RenderDevice(String kind, String pci, String vendor, String node) {
	/** Declarative environment update for launching a worker on this device. */
	public record EnvPatch(Map<String, String> set, List<String> unset) {
		public void applyTo(Map<String, String> env) {
			unset.forEach(env::remove);
			env.putAll(set);
		}
	}

	private static final Path DRM = Path.of("/sys/class/drm");
	private static final Path KFD = Path.of("/sys/class/kfd/kfd/topology/nodes");
	private static final String NVIDIA = "0x10de";
	private static final String AMD = "0x1002";
	private static final String INTEL = "0x8086";

	private static final List<String> MANAGED_ENV_KEYS = List.of(
		"DRI_PRIME", "MESA_VK_DEVICE_SELECT", "MESA_VK_DEVICE_SELECT_FORCE_DEFAULT_DEVICE",
		"VK_ICD_FILENAMES", "VK_DRIVER_FILES", "VK_ADD_DRIVER_FILES",
		"LIBGL_ALWAYS_SOFTWARE", "MESA_LOADER_DRIVER_OVERRIDE", "GALLIUM_DRIVER", "SDL_HINT_EGL_DEVICE",
		"__EGL_VENDOR_LIBRARY_DIRS", "__EGL_VENDOR_LIBRARY_FILENAMES", "__NV_PRIME_RENDER_OFFLOAD", "__GLX_VENDOR_LIBRARY_NAME"
	);

	public static RenderDevice resolve(String request) throws IOException {
		String id = normalizeRequest(request);
		if (id.equals("auto") || id.equals("cpu")) {
			return new RenderDevice(id, "", "", "");
		}
		List<RenderDevice> found = devices();
		if (id.equals("cpu-auto")) {
			return selectCpuAuto(found);
		}
		return select(id, found);
	}

	/**
	 * Lists accessible Linux DRM render devices (empty if {@code /sys/class/drm} is unavailable).
	 */
	public static List<RenderDevice> available() throws IOException {
		return devices();
	}

	/**
	 * CPU-only default: uses an accessible integrated GPU on consumer CPUs when present (never
	 * touching discrete GPUs), falling back to Mesa software rendering otherwise.
	 */
	public static RenderDevice selectCpuAuto(List<RenderDevice> devices) {
		return devices.stream().filter(d -> d.kind.equals("integrated")).findFirst()
			.orElseGet(() -> new RenderDevice("cpu", "", "", ""));
	}

	private static String normalizeRequest(String request) {
		String id = request == null ? "cpu-auto" : request.trim().toLowerCase(Locale.ROOT);
		if (id.isEmpty() || id.equals("cpu_auto") || id.equals("cpu-igpu")) {
			return "cpu-auto";
		}
		if (id.equals("software")) {
			return "cpu";
		}
		if (id.equals("igpu")) {
			return "integrated";
		}
		if (id.startsWith("/dev/dri/")) {
			return id.substring("/dev/dri/".length());
		}
		return id;
	}

	public static RenderDevice select(String id, List<RenderDevice> devices) {
		String normalized = normalizeRequest(id);
		if (normalized.equals("cpu-auto")) {
			return selectCpuAuto(devices);
		}
		if (normalized.startsWith("cuda:")) {
			int idx = parseIndex(normalized.substring("cuda:".length()), id);
			List<RenderDevice> nvidia = devices.stream().filter(d -> d.vendor.equals(NVIDIA)).toList();
			if (idx < nvidia.size()) {
				return nvidia.get(idx);
			}
			throw new IllegalArgumentException("No NVIDIA GPU at index " + idx + ". Found " + nvidia);
		}
		if (normalized.startsWith("gpu:") || normalized.matches("[0-9]+")) {
			String digits = normalized.startsWith("gpu:") ? normalized.substring("gpu:".length()) : normalized;
			int idx = parseIndex(digits, id);
			if (idx < devices.size()) {
				return devices.get(idx);
			}
			throw new IllegalArgumentException("No GPU at index " + idx + ". Found " + devices);
		}
		return devices.stream()
			.filter(d -> d.pci.equals(normalized)
				|| d.node.toLowerCase(Locale.ROOT).equals(normalized)
				|| !d.kind.equals("unknown") && d.kind.equals(normalized))
			.findFirst()
			.orElseThrow(() -> new IllegalArgumentException(
				"No GPU matching " + id + ". Use cpu-auto, cpu, discrete, integrated, a render node, GPU index or PCI address. Found " + devices));
	}

	private static int parseIndex(String digits, String original) {
		try {
			int idx = Integer.parseInt(digits);
			if (idx < 0) {
				throw new IllegalArgumentException("GPU index must be non-negative: " + original);
			}
			return idx;
		} catch (NumberFormatException e) {
			throw new IllegalArgumentException("Invalid GPU index: " + original, e);
		}
	}

	private static List<RenderDevice> devices() throws IOException {
		List<RenderDevice> devices = new ArrayList<>();
		if (!Files.isDirectory(DRM)) {
			return devices;
		}
		try (Stream<Path> paths = Files.list(DRM)) {
			for (Path render : paths.filter(p -> p.getFileName().toString().startsWith("renderD")).sorted().toList()) {
				String node = render.getFileName().toString();
				Path device = render.resolve("device");
				if (!Files.isReadable(device.resolve("vendor")) || !Files.isWritable(Path.of("/dev/dri", node))) {
					continue;
				}
				String pci = device.toRealPath().getFileName().toString();
				String vendor = Files.readString(device.resolve("vendor")).trim();
				String kind = switch (vendor) {
					case NVIDIA -> "discrete";
					case INTEL -> pci.endsWith(":00:02.0") ? "integrated" : "discrete";
					case AMD -> amdKind(node);
					default -> null;
				};
				if (kind != null) {
					devices.add(new RenderDevice(kind, pci, vendor, node));
				}
			}
		}
		return devices;
	}

	/** AMD's topology distinguishes shared system memory from a discrete card's local memory. */
	private static String amdKind(String node) throws IOException {
		if (Files.isDirectory(KFD)) {
			try (Stream<Path> nodes = Files.list(KFD)) {
				for (Path path : nodes.toList()) {
					Path file = path.resolve("properties");
					if (Files.isReadable(file)) {
						List<String> properties = Files.readAllLines(file);
						if (properties.contains("drm_render_minor " + node.substring("renderD".length()))) {
							return properties.contains("local_mem_size 0") ? "integrated" : "discrete";
						}
					}
				}
			}
		}
		return "unknown";
	}

	public boolean useNvenc() {
		return kind.equals("auto") || vendor.equals(NVIDIA);
	}

	/** Mesa opens the selected render node. Check that even if the renderer string omits the model. */
	public void verify(String renderer, String type) throws IOException {
		if (kind.equals("auto")) {
			return;
		}
		String name = renderer.toLowerCase(Locale.ROOT);
		boolean software = type.equals("CPU") || name.contains("llvmpipe") || name.contains("softpipe");
		boolean matches = kind.equals("cpu") ? software : !software && (vendor.equals(NVIDIA)
			? name.contains("nvidia") : hasOpenNode());
		if (!matches) {
			throw new IOException("Requested " + this + " but Minecraft selected " + renderer + " (" + type + ")");
		}
	}

	private boolean hasOpenNode() throws IOException {
		Path target = Path.of("/dev/dri", node);
		try (Stream<Path> files = Files.list(Path.of("/proc/self/fd"))) {
			for (Path fd : files.toList()) {
				try {
					if (Files.readSymbolicLink(fd).equals(target)) {
						return true;
					}
				} catch (java.nio.file.NoSuchFileException closed) {
					// Another thread closed the descriptor during enumeration.
				}
			}
			return false;
		}
	}

	/** Computes the environment variables to set and unset for running a worker on this device. */
	public EnvPatch envPatch() throws IOException {
		if (kind.equals("auto")) {
			return new EnvPatch(Map.of(), List.of());
		}
		Map<String, String> set = new LinkedHashMap<>();
		boolean nvidia = vendor.equals(NVIDIA);
		String egl = nvidia ? "nvidia" : "mesa";
		String driver = switch (vendor) {
			case NVIDIA -> "nvidia";
			case AMD -> "radeon";
			case INTEL -> "intel";
			default -> "lvp";
		};
		manifest(set, "__EGL_VENDOR_LIBRARY_FILENAMES", "glvnd/egl_vendor.d", egl);
		manifest(set, "VK_DRIVER_FILES", "vulkan/icd.d", driver + "_icd");
		if (kind.equals("cpu")) {
			set.put("LIBGL_ALWAYS_SOFTWARE", "true");
			set.put("GALLIUM_DRIVER", "llvmpipe");
		} else if (nvidia) {
			set.put("__GLX_VENDOR_LIBRARY_NAME", "nvidia");
		} else {
			set.put("DRI_PRIME", "pci-" + pci.replace(':', '_').replace('.', '_'));
			set.put("MESA_VK_DEVICE_SELECT_FORCE_DEFAULT_DEVICE", "1");
		}
		List<String> unset = MANAGED_ENV_KEYS.stream().filter(k -> !set.containsKey(k)).toList();
		return new EnvPatch(Collections.unmodifiableMap(set), unset);
	}

	/** Restrict both driver loaders in the child process only, including when Minecraft switches backend. */
	public void configure(Map<String, String> env) throws IOException {
		envPatch().applyTo(env);
	}

	private static void manifest(Map<String, String> env, String key, String directory, String driver) throws IOException {
		for (String prefix : List.of("/etc", "/usr/share", "/usr/local/share")) {
			Path dir = Path.of(prefix, directory);
			if (Files.isDirectory(dir)) {
				try (Stream<Path> files = Files.list(dir)) {
					var match = files.filter(p -> p.getFileName().toString().matches("([0-9]+_)?" + driver + "(\\.[^.]+)?\\.json"))
						.filter(p -> !p.toString().contains("i686")).sorted().findFirst();
					if (match.isPresent()) {
						env.put(key, match.get().toString());
						return;
					}
				}
			}
		}
	}
}
