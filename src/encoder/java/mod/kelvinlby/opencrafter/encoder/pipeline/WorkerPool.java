package mod.kelvinlby.opencrafter.encoder.pipeline;

import mod.kelvinlby.opencrafter.encoder.EncoderLog;
import mod.kelvinlby.opencrafter.encoder.config.Job;
import mod.kelvinlby.opencrafter.encoder.config.RenderDevice;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Runs jobs in worker clients, {@code workers} at a time, as the {@link JobScheduler} lets them
 * start. Delegates process supervision and log tail diagnostics to {@link WorkerProcessMonitor}.
 */
final class WorkerPool {
	private static final long SPACE_CHECK_MILLIS = 5_000;

	private final EncodeOptions options;
	private final WorkerLaunch launch;
	private final RenderDevice device;
	private volatile EncodeOptions.Display display;
	private final Path workDir;
	private final RunReport report;
	private final JobScheduler scheduler;
	private final Map<JobScheduler.Lease, Process> running = new ConcurrentHashMap<>();

	WorkerPool(EncodeOptions options, WorkerLaunch launch, RenderDevice device, Path workDir, RunReport report, JobScheduler scheduler) {
		this.options = options;
		this.launch = launch;
		this.device = device;
		this.display = options.display();
		this.workDir = workDir;
		this.report = report;
		this.scheduler = scheduler;
		Runtime.getRuntime().addShutdownHook(new Thread(() -> running.values().forEach(WorkerProcessMonitor::terminate)));
	}

	/** Runs jobs until the scheduler has none left that fit. */
	void run() throws InterruptedException {
		Thread guard = Thread.ofPlatform().name("encoder-space-guard").daemon().start(this::guardSpace);
		List<Thread> threads = new ArrayList<>();
		for (int slot = 0; slot < options.workers(); slot++) {
			int id = slot;
			threads.add(Thread.ofPlatform().name("encoder-worker-" + id).start(() -> serve(id)));
		}
		for (Thread thread : threads) {
			thread.join();
		}
		guard.interrupt();
	}

	private void serve(int slot) {
		try {
			Path gameDir = workDir.resolve("workers").resolve("w" + slot);
			WorkerProfile.prepare(options.profile(), gameDir, options.config().backend);
			for (Optional<JobScheduler.Lease> lease = scheduler.next(); lease.isPresent(); lease = scheduler.next()) {
				runWithRetries(slot, gameDir, lease.get());
			}
		} catch (IOException e) {
			EncoderLog.LOGGER.error("Worker slot {} could not prepare its game directory", slot, e);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}

	/** Stops the job with the most left to write whenever the disk gets close to full. */
	private void guardSpace() {
		try {
			while (true) {
				Thread.sleep(SPACE_CHECK_MILLIS);
				scheduler.evictIfLow().ifPresent(lease -> {
					EncoderLog.LOGGER.warn("Output disk almost full: stopping {} to let the others finish", lease.job().name());
					Process process = running.get(lease);
					if (process != null) {
						WorkerProcessMonitor.terminate(process);
					}
				});
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}

	private void runWithRetries(int slot, Path gameDir, JobScheduler.Lease lease) throws InterruptedException {
		Job job = lease.job();
		EncoderLog.LOGGER.info("[w{}] {}: {} min of replay, about {} GB (free {} GB)", slot, job.name(),
			Math.round(lease.planned.capturedSeconds() / 60), gigabytes(lease.estimate), gigabytes(scheduler.freeBytes()));
		String failure = null;
		for (int attempt = 0; attempt <= options.retries(); attempt++) {
			long started = System.nanoTime();
			EncodeOptions.Display selected = display;
			failure = attempt(slot, gameDir, lease, attempt, selected);
			if (failure != null && !lease.evicted() && selected == EncodeOptions.Display.OFFSCREEN
				&& WorkerProcessMonitor.needsVirtualDisplay(WorkerProcessMonitor.logTail(logOf(job)))) {
				// Some Vulkan drivers cannot create a headless surface. Xvfb supplies only
				// the window, retaining the selected hardware and the profile's backend.
				display = EncodeOptions.Display.XVFB;
				EncoderLog.LOGGER.info("No Vulkan headless surface. Retrying {} with Xvfb", job.name());
				failure = attempt(slot, gameDir, lease, attempt, display);
			}
			if (failure == null) {
				succeeded(lease, (System.nanoTime() - started) / 1e9);
				return;
			}
			EncoderLog.LOGGER.warn("{}: attempt {} failed: {}", job.name(), attempt + 1, failure);
			if (lease.evicted() || ranOutOfSpace(job)) {
				ended(lease, () -> report.pending(job, "ran out of disk space while encoding"));
				return;
			}
		}
		String reason = failure;
		ended(lease, () -> report.failed(job, reason));
	}

	private void succeeded(JobScheduler.Lease lease, double seconds) {
		Job job = lease.job();
		scheduler.finished(lease, OutputDisk.sizeOf(job.outputPath()), true);
		report.done(job, seconds);
		deleteTranslatedCopy(job, workDir);
	}

	/** A job that will not be retried in this run: its unfinished episode goes, then it is reported. */
	private void ended(JobScheduler.Lease lease, Runnable reportIt) {
		Job job = lease.job();
		try {
			WorkerProfile.deleteRecursively(job.outputPath());
		} catch (IOException e) {
			EncoderLog.LOGGER.error("{}: could not delete the unfinished episode {}", job.name(), job.outputPath(), e);
		}
		scheduler.finished(lease, 0, false);
		reportIt.run();
	}

	/** The translated recording is only an ephemeral cache for this job unless a shared {@code via.cacheDir} is configured. */
	static void deleteTranslatedCopy(Job job, Path workDir) {
		String cacheDir = job.config().via.cacheDir;
		if (cacheDir != null && !cacheDir.isBlank()) {
			return;
		}
		Path recording = job.recordingPath().toAbsolutePath().normalize();
		if (recording.startsWith(workDir.resolve("native").toAbsolutePath().normalize())) {
			try {
				Files.deleteIfExists(recording);
			} catch (IOException e) {
				EncoderLog.LOGGER.warn("{}: could not delete the translated recording {}", job.name(), recording, e);
			}
		}
	}

	private boolean ranOutOfSpace(Job job) {
		return scheduler.lowOnSpace() || WorkerProcessMonitor.containsNoSpace(logOf(job));
	}

	/** @return null on success, otherwise why it failed */
	private String attempt(int slot, Path gameDir, JobScheduler.Lease lease, int attempt, EncodeOptions.Display selected) throws InterruptedException {
		Job job = lease.job();
		Path log = logOf(job);
		try {
			WorkerProfile.deleteRecursively(job.outputPath());
			Files.createDirectories(log.getParent());
			Path jobFile = gameDir.resolve("encoder-job.json");
			job.write(jobFile);
			Files.writeString(log, "=== attempt " + (attempt + 1) + " on worker " + slot + " " + selected + "\n", java.nio.file.StandardOpenOption.CREATE,
				java.nio.file.StandardOpenOption.APPEND);
			EncoderLog.LOGGER.info("[w{}] {} started", slot, job.name());
			Process process = launch.process(gameDir, jobFile, job.config(), selected, device, log).start();
			running.put(lease, process);
			try {
				return lease.evicted()
					? WorkerProcessMonitor.stopForDiskSpace(process)
					: WorkerProcessMonitor.waitFor(process, log, job.outputPath(), options.stallMinutes());
			} finally {
				running.remove(lease);
			}
		} catch (IOException e) {
			return "could not start the worker: " + e.getMessage();
		}
	}

	private Path logOf(Job job) {
		return workDir.resolve("logs").resolve(job.name() + ".log");
	}

	static boolean needsVirtualDisplay(String log) {
		return WorkerProcessMonitor.needsVirtualDisplay(log);
	}

	private static String gigabytes(long bytes) {
		return String.format(java.util.Locale.ROOT, "%.1f", bytes / (double) (1L << 30));
	}
}
