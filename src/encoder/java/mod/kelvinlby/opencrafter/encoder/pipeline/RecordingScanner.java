package mod.kelvinlby.opencrafter.encoder.pipeline;

import com.google.gson.Gson;
import mod.kelvinlby.opencrafter.encoder.format.Recording;
import mod.kelvinlby.opencrafter.encoder.format.RecordingClip;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;

/** Finds every recording under the given paths (a session folder counts as one recording). */
final class RecordingScanner {
	private RecordingScanner() {
	}

	record Input(Path path, @Nullable RecordingClip clip) {
		String name() {
			String base = Recording.baseName(path);
			return clip == null ? base : base + "-" + clip.startMicros() + "-" + clip.endMicros();
		}
	}

	static List<Input> inputs(List<Path> paths) throws IOException {
		List<Input> result = new ArrayList<>();
		Gson gson = new Gson();
		for (Path path : find(paths)) {
			if (path.toString().endsWith(".jsonl")) {
				try (var lines = Files.lines(path)) {
					lines.filter(line -> !line.isBlank()).forEach(line -> {
						RecordingClip clip = gson.fromJson(line, RecordingClip.class);
						Path source = path.toAbsolutePath().resolveSibling(clip.source()).normalize();
						result.add(new Input(source, clip));
					});
				} catch (RuntimeException e) {
					throw new IOException("Invalid clip list " + path, e);
				}
			} else {
				result.add(new Input(path, null));
			}
		}
		return result;
	}

	static List<Path> find(List<Path> inputs) throws IOException {
		List<Path> found = new ArrayList<>();
		for (Path input : inputs) {
			if (!Files.isDirectory(input) || Recording.looksLikeRecording(input)) {
				found.add(input);
				continue;
			}
			Files.walkFileTree(input, new SimpleFileVisitor<>() {
				@Override
				public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
					if (!dir.equals(input) && Recording.looksLikeRecording(dir)) {
						found.add(dir);
						return FileVisitResult.SKIP_SUBTREE;
					}
					return FileVisitResult.CONTINUE;
				}

				@Override
				public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
					if (Recording.looksLikeRecording(file)) {
						found.add(file);
					}
					return FileVisitResult.CONTINUE;
				}
			});
		}
		return found.stream().distinct().sorted().toList();
	}
}
