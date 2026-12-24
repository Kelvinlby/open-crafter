package mod.kelvinlby.opencrafter.encoder.pipeline;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/** Process liveness, stall detection, termination, and log tail diagnostics for worker clients. */
final class WorkerProcessMonitor {
	private static final long POLL_MILLIS = 2_000;
	private static final int LOG_TAIL_BYTES = 64 * 1024;
	private static final String NO_SPACE = "No space left on device";

	private WorkerProcessMonitor() {
	}

	static void terminate(Process process) {
		// xvfb-run wraps both the virtual display and the JVM. Include ffmpeg as well.
		process.descendants().forEach(ProcessHandle::destroyForcibly);
		process.destroyForcibly();
	}

	static String stopForDiskSpace(Process process) throws InterruptedException {
		terminate(process);
		process.waitFor();
		return "stopped: the output disk is almost full";
	}

	static String waitFor(Process process, Path log, Path episode, int stallMinutes) throws InterruptedException, IOException {
		long lastProgress = System.nanoTime();
		long lastSignal = -1;
		long stallNanos = TimeUnit.MINUTES.toNanos(stallMinutes);
		while (!process.waitFor(POLL_MILLIS, TimeUnit.MILLISECONDS)) {
			long signal = Files.size(log) + newestModification(episode);
			if (signal != lastSignal) {
				lastSignal = signal;
				lastProgress = System.nanoTime();
			} else if (System.nanoTime() - lastProgress > stallNanos) {
				terminate(process);
				process.waitFor();
				return "no progress for " + stallMinutes + " min; killed (see " + log + ")";
			}
		}
		if (process.exitValue() != 0) {
			String reason = logTail(log).lines().filter(line -> line.contains("java.io.IOException: "))
				.map(line -> line.substring(line.indexOf("java.io.IOException: ") + "java.io.IOException: ".length()))
				.reduce((first, last) -> last).orElse("worker exited with " + process.exitValue());
			return reason + " (see " + log + ")";
		}
		if (!Files.isRegularFile(episode.resolve("episode.json"))) {
			return "worker exited without finishing the episode (see " + log + ")";
		}
		return null;
	}

	static boolean needsVirtualDisplay(String log) {
		return log.contains("Failed to create window surface: VK_EXT_headless_surface");
	}

	static boolean containsNoSpace(Path log) {
		return logTail(log).contains(NO_SPACE);
	}

	static String logTail(Path log) {
		try (RandomAccessFile file = new RandomAccessFile(log.toFile(), "r")) {
			long length = file.length();
			byte[] tail = new byte[(int) Math.min(length, LOG_TAIL_BYTES)];
			file.seek(length - tail.length);
			file.readFully(tail);
			String text = new String(tail, StandardCharsets.UTF_8);
			return text.substring(Math.max(0, text.lastIndexOf("=== attempt ")));
		} catch (IOException e) {
			return "";
		}
	}

	private static long newestModification(Path dir) throws IOException {
		if (!Files.isDirectory(dir)) {
			return 0;
		}
		try (Stream<Path> files = Files.list(dir)) {
			return files.mapToLong(f -> f.toFile().lastModified() + f.toFile().length()).max().orElse(0);
		}
	}
}
