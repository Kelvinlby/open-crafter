package mod.kelvinlby.opencrafter.encoder.pipeline;

import org.jspecify.annotations.Nullable;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Shared command-line flag parser for encoder pipeline CLIs ({@code --flag value} and {@code --flag=value}). */
final class CliArgs {
	private final Map<String, List<String>> values;
	private final Set<String> flags;

	private CliArgs(Map<String, List<String>> values, Set<String> flags) {
		this.values = values;
		this.flags = flags;
	}

	static CliArgs parse(String[] argv, Set<String> booleanFlags) {
		Map<String, List<String>> values = new LinkedHashMap<>();
		Set<String> presentFlags = new java.util.HashSet<>();
		for (int i = 0; i < argv.length; i++) {
			String arg = argv[i];
			if (!arg.startsWith("--")) {
				throw new IllegalArgumentException("Unexpected argument: " + arg);
			}
			int eq = arg.indexOf('=');
			String key = eq >= 0 ? arg.substring(0, eq) : arg;
			String value = eq >= 0 ? arg.substring(eq + 1) : null;
			if (value == null && booleanFlags.contains(key)) {
				presentFlags.add(key);
				continue;
			}
			if (value == null) {
				if (i + 1 >= argv.length) {
					throw new IllegalArgumentException("Missing value for " + key);
				}
				value = argv[++i];
			}
			values.computeIfAbsent(key, k -> new ArrayList<>()).add(value);
		}
		return new CliArgs(values, presentFlags);
	}

	void requireOnly(Set<String> allowed) {
		for (String key : values.keySet()) {
			if (!allowed.contains(key)) {
				throw new IllegalArgumentException("Unknown option " + key);
			}
		}
		for (String key : flags) {
			if (!allowed.contains(key)) {
				throw new IllegalArgumentException("Unknown option " + key);
			}
		}
	}

	boolean hasFlag(String key) {
		return flags.contains(key) || Boolean.parseBoolean(optional(key, "false"));
	}

	@Nullable String optional(String key, @Nullable String fallback) {
		List<String> list = values.get(key);
		if (list == null || list.isEmpty()) {
			return fallback;
		}
		return list.getLast();
	}

	String require(String key) {
		String value = optional(key, null);
		if (value == null) {
			throw new IllegalArgumentException("Missing required option " + key);
		}
		return value;
	}

	List<String> all(String key) {
		return List.copyOf(values.getOrDefault(key, List.of()));
	}

	List<Path> allPaths(String key) {
		return all(key).stream().map(Path::of).toList();
	}

	int optionalInt(String key, int fallback) {
		String value = optional(key, null);
		return value == null ? fallback : Integer.parseInt(value);
	}

	long optionalLong(String key, long fallback) {
		String value = optional(key, null);
		return value == null ? fallback : Long.parseLong(value);
	}

	double optionalDouble(String key, double fallback) {
		String value = optional(key, null);
		return value == null ? fallback : Double.parseDouble(value);
	}

	boolean optionalBoolean(String key, boolean fallback) {
		String value = optional(key, null);
		if (value == null) {
			return flags.contains(key) || fallback;
		}
		if (value.equalsIgnoreCase("true") || value.equals("1")) {
			return true;
		}
		if (value.equalsIgnoreCase("false") || value.equals("0")) {
			return false;
		}
		throw new IllegalArgumentException("Invalid boolean for " + key + ": " + value);
	}
}
