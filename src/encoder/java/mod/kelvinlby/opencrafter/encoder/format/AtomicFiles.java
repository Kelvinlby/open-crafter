package mod.kelvinlby.opencrafter.encoder.format;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/** Atomic file publication helpers with a safe fallback when atomic moves are unsupported. */
public final class AtomicFiles {
	private AtomicFiles() {
	}

	/**
	 * Moves {@code source} to {@code target}, replacing any existing file atomically when supported
	 * by the filesystem and falling back to a regular replacing move otherwise.
	 */
	public static void moveReplacing(Path source, Path target) throws IOException {
		try {
			Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
		} catch (AtomicMoveNotSupportedException e) {
			Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
		}
	}
}
