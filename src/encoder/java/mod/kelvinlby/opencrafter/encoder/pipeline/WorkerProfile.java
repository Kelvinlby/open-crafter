package mod.kelvinlby.opencrafter.encoder.pipeline;

import mod.kelvinlby.opencrafter.encoder.EncoderLog;
import mod.kelvinlby.opencrafter.encoder.format.EncoderVersion;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

/**
 * A worker's game directory, made from a template Minecraft profile ({@code run/} or custom dir):
 * its options, mod settings, shader packs and resource packs, so every worker renders exactly as
 * configured there. Large read-only folders are linked, everything the game may write is copied;
 * worlds, logs, auth/account files, and heavy runtime directories are never copied.
 */
final class WorkerProfile {
	static final Set<String> SKIPPED = Set.of(
		"saves", "logs", "crash-reports", "screenshots", "debug", "downloads", "command_history.txt",
		"launcher_accounts.json", "launcher_profiles.json", "usercache.json", "realms_persistence.json", "usernamecache.json",
		"assets", "libraries", "versions", "runtime", "natives", ".fabric", ".mixin.out",
		"replay_recordings", "schematics", "backups", "webcache2"
	);
	private static final Set<String> LINKED = Set.of("mods", "shaderpacks", "resourcepacks", "resources");

	private WorkerProfile() {
	}

	/** Makes {@code gameDir} a fresh copy of {@code profile}, using the default Minecraft data version. */
	static void prepare(@Nullable Path profile, Path gameDir, String backend) throws IOException {
		prepare(profile, gameDir, backend, EncoderVersion.dataVersion());
	}

	/** Makes {@code gameDir} a fresh copy of {@code profile}; fails fast if an explicit non-null profile does not exist. */
	static void prepare(@Nullable Path profile, Path gameDir, String backend, int dataVersion) throws IOException {
		if (profile != null && !Files.isDirectory(profile)) {
			throw new IOException("Template Minecraft profile directory does not exist: " + profile);
		}
		deleteRecursively(gameDir);
		Path temp = gameDir.resolveSibling(gameDir.getFileName() + ".tmp");
		deleteRecursively(temp);
		Files.createDirectories(temp);
		if (profile != null) {
			Path profileRoot = profile.toRealPath();
			try (Stream<Path> entries = Files.list(profile)) {
				for (Path entry : entries.toList()) {
					place(profileRoot, entry, temp.resolve(entry.getFileName().toString()));
				}
			}
		}
		configureWindow(temp.resolve("options.txt"), backend, dataVersion);
		Files.move(temp, gameDir);
	}

	/**
	 * The window is created before any mod code runs, from {@code options.txt}: fullscreen would size
	 * the framebuffer to the display mode instead of the capture size.
	 */
	private static void configureWindow(Path options, String backend, int dataVersion) throws IOException {
		List<String> lines = Files.isRegularFile(options) ? Files.readAllLines(options) : new ArrayList<>();
		lines.removeIf(line -> line.startsWith("fullscreen:") || line.startsWith("onboardAccessibility:")
			|| line.startsWith("overrideWidth:") || line.startsWith("overrideHeight:"));
		// A fresh profile otherwise stops at the first-launch prompt, before the title screen.
		lines.add("fullscreen:false");
		lines.add("onboardAccessibility:false");
		if (!backend.equals("profile")) {
			lines.removeIf(line -> line.startsWith("preferredGraphicsBackend:"));
			if (lines.stream().noneMatch(line -> line.startsWith("version:"))) {
				lines.addFirst("version:" + dataVersion);
			}
			lines.add("preferredGraphicsBackend:\"" + backend + "\"");
		}
		if (Files.isSymbolicLink(options)) {
			Files.delete(options);
		}
		Files.write(options, lines);
	}

	private static void place(Path profileRoot, Path entry, Path target) throws IOException {
		String name = entry.getFileName().toString();
		if (SKIPPED.contains(name)) {
			return;
		}
		if (Files.isSymbolicLink(entry) && !Files.exists(entry)) {
			EncoderLog.LOGGER.warn("Skipping dangling symlink in profile: {}", entry);
			return;
		}
		if (LINKED.contains(name)) {
			Files.createSymbolicLink(target, entry.toAbsolutePath());
		} else {
			copyRecursively(profileRoot, entry, target);
		}
	}

	private static void copyRecursively(Path profileRoot, Path source, Path target) throws IOException {
		if (Files.isSymbolicLink(source)) {
			copySymlink(profileRoot, source, target);
			return;
		}
		if (!Files.isDirectory(source, LinkOption.NOFOLLOW_LINKS)) {
			Files.copy(source, target, StandardCopyOption.COPY_ATTRIBUTES);
			return;
		}
		Files.walkFileTree(source, new SimpleFileVisitor<>() {
			@Override
			public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
				Files.createDirectories(target.resolve(source.relativize(dir).toString()));
				return FileVisitResult.CONTINUE;
			}

			@Override
			public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
				Path dst = target.resolve(source.relativize(file).toString());
				if (attrs.isSymbolicLink()) {
					copySymlink(profileRoot, file, dst);
					return FileVisitResult.CONTINUE;
				}
				Files.copy(file, dst, StandardCopyOption.COPY_ATTRIBUTES);
				return FileVisitResult.CONTINUE;
			}
		});
	}

	private static void copySymlink(Path profileRoot, Path src, Path dst) throws IOException {
		if (!Files.exists(src)) {
			EncoderLog.LOGGER.warn("Skipping dangling symlink in profile: {}", src);
			return;
		}
		Path linkTarget = Files.readSymbolicLink(src);
		if (!linkTarget.isAbsolute()) {
			Path resolved = src.toRealPath();
			if (!resolved.startsWith(profileRoot)) {
				Files.createSymbolicLink(dst, resolved);
				return;
			}
		}
		Files.copy(src, dst, LinkOption.NOFOLLOW_LINKS);
	}

	static void deleteRecursively(Path path) throws IOException {
		if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
			return;
		}
		Files.walkFileTree(path, new SimpleFileVisitor<>() {
			@Override
			public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
				Files.delete(file);
				return FileVisitResult.CONTINUE;
			}

			@Override
			public FileVisitResult postVisitDirectory(Path dir, IOException e) throws IOException {
				Files.delete(dir);
				return FileVisitResult.CONTINUE;
			}
		});
	}
}
