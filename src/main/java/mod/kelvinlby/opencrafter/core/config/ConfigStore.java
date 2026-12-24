package mod.kelvinlby.opencrafter.core.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * Loads, holds and atomically persists {@link OpenCrafterConfig} as JSON. Editors work on a
 * {@link #copy()} and hand it back through {@link #replace}, which tells the change listeners.
 */
public final class ConfigStore {
	private static final Logger LOGGER = LoggerFactory.getLogger("open-crafter/config");
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

	private final Path file;
	private final List<BiConsumer<OpenCrafterConfig, OpenCrafterConfig>> listeners = new CopyOnWriteArrayList<>();
	private volatile OpenCrafterConfig current;

	private ConfigStore(Path file, OpenCrafterConfig initial) {
		this.file = file;
		this.current = initial;
	}

	public static ConfigStore load(Path file) {
		ConfigStore store = new ConfigStore(file, readOrDefault(file));
		store.save(store.current);
		return store;
	}

	public OpenCrafterConfig get() {
		return current;
	}

	/** Applies a change and persists it. Saving happens on the calling thread; keep it off hot paths. */
	public synchronized void update(Consumer<OpenCrafterConfig> change) {
		OpenCrafterConfig next = copyOf(current);
		change.accept(next);
		next.normalize();
		save(next);
		current = next;
	}

	/** A deep, independent copy of the current settings to edit. */
	public OpenCrafterConfig copy() {
		return copyOf(current);
	}

	public static OpenCrafterConfig copyOf(OpenCrafterConfig config) {
		OpenCrafterConfig copy = GSON.fromJson(GSON.toJsonTree(config), OpenCrafterConfig.class);
		copy.normalize();
		return copy;
	}

	/** Persists edited settings, swaps them in, then calls every listener with (old, new). */
	public void replace(OpenCrafterConfig edited) {
		edited.normalize();
		OpenCrafterConfig old;
		synchronized (this) {
			old = current;
			save(edited);
			current = edited;
		}
		for (BiConsumer<OpenCrafterConfig, OpenCrafterConfig> listener : listeners) {
			try {
				listener.accept(old, edited);
			} catch (RuntimeException e) {
				LOGGER.error("Config change listener failed", e);
			}
		}
	}

	/** Called after {@link #replace}, on the replacing thread, with the old and the new settings. */
	public void onReplace(BiConsumer<OpenCrafterConfig, OpenCrafterConfig> listener) {
		listeners.add(listener);
	}

	private synchronized void save(OpenCrafterConfig config) {
		try {
			Path parent = file.getParent();
			if (parent != null) {
				Files.createDirectories(parent);
			}
			Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
			try (Writer writer = Files.newBufferedWriter(tmp)) {
				GSON.toJson(config, writer);
			}
			moveReplacing(tmp, file);
		} catch (IOException e) {
			throw new IllegalStateException("Cannot save config " + file, e);
		}
	}

	private static void moveReplacing(Path source, Path target) throws IOException {
		try {
			Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
		} catch (AtomicMoveNotSupportedException ignored) {
			Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
		}
	}

	private static OpenCrafterConfig readOrDefault(Path file) {
		if (!Files.exists(file)) {
			return new OpenCrafterConfig();
		}
		try (Reader reader = Files.newBufferedReader(file)) {
			OpenCrafterConfig config = GSON.fromJson(reader, OpenCrafterConfig.class);
			if (config == null) {
				return new OpenCrafterConfig();
			}
			config.normalize();
			return config;
		} catch (IOException | JsonParseException e) {
			backupCorrupt(file, e);
			return new OpenCrafterConfig();
		}
	}

	private static void backupCorrupt(Path file, Exception cause) {
		Path backup = file.resolveSibling(file.getFileName() + ".corrupt");
		LOGGER.warn("Could not parse config {}; preserving backup at {} and falling back to defaults", file, backup, cause);
		try {
			Files.copy(file, backup, StandardCopyOption.REPLACE_EXISTING);
		} catch (IOException backupError) {
			LOGGER.warn("Could not back up corrupt config {} to {}", file, backup, backupError);
		}
	}
}
