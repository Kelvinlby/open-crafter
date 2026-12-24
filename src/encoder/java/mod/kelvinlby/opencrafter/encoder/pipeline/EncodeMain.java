package mod.kelvinlby.opencrafter.encoder.pipeline;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import mod.kelvinlby.opencrafter.encoder.EncoderLog;
import mod.kelvinlby.opencrafter.encoder.config.Job;
import mod.kelvinlby.opencrafter.encoder.config.RenderDevice;
import mod.kelvinlby.opencrafter.encoder.config.ViaConfig;
import mod.kelvinlby.opencrafter.encoder.format.McrecHeader;
import mod.kelvinlby.opencrafter.encoder.format.Recording;
import mod.kelvinlby.opencrafter.encoder.format.RecordingClip;
import mod.kelvinlby.opencrafter.encoder.format.RecordingReader;
import mod.kelvinlby.opencrafter.encoder.translate.RecordingTranslator;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The encoder ({@code ./gradlew encode}): finds recordings, brings each into the native protocol
 * (Via, in this process, in parallel), and replays them in parallel headless worker clients that
 * write one episode folder each. Recordings whose episode already exists are skipped, so a run can
 * be repeated to pick up new recordings, retry failed ones or continue one that paused because the
 * output disk was full ({@link PauseMarker}). An episode folder is complete once it has
 * {@code episode.json}; anything less is deleted, never left behind.
 */
public final class EncodeMain {
	private static final String WORK_DIR = ".encoder";

	private EncodeMain() {
	}

	public static void main(String[] args) throws Exception {
		EncodeOptions options;
		WorkerLaunch launch;
		RenderDevice device;
		try {
			EncodeOptions parsed = EncodeOptions.parse(args);
			launch = WorkerLaunch.read(parsed.launch());
			device = RenderDevice.resolve(parsed.config().gpu);
			options = parsed.withDefaultProfile(Path.of(launch.profileDir())).withConfig(VideoEncoders.resolve(parsed.config(), device));
		} catch (IllegalArgumentException e) {
			System.err.println(e.getMessage());
			System.exit(2);
			return;
		}
		EncoderLog.LOGGER.info("Worker renderer: {}", device);
		System.exit(run(options, launch, device) ? 0 : 1);
	}

	private static boolean run(EncodeOptions options, WorkerLaunch launch, RenderDevice device) throws IOException, InterruptedException {
		Path output = options.output().toAbsolutePath();
		Path work = output.resolve(WORK_DIR);
		Files.createDirectories(work);
		List<RecordingScanner.Input> recordings = RecordingScanner.inputs(options.inputs());
		if (options.config().startSeconds > 0 && recordings.stream().anyMatch(input -> input.clip() != null)) {
			throw new IOException("A clip list already specifies start times. Set startSeconds to zero.");
		}
		RunReport report = new RunReport();
		report.planned(recordings.size());
		EncoderLog.LOGGER.info("{} recordings, {} workers ({}), profile {}", recordings.size(), options.workers(),
			options.display().name().toLowerCase(java.util.Locale.ROOT), options.profile());

		JobScheduler scheduler = new JobScheduler(new OutputDisk(output), options.reserveBytes(),
			SizeEstimate.initialBytesPerSecond(options.config()));
		AtomicInteger preparing = new AtomicInteger(recordings.size());
		ExecutorService translators = Executors.newFixedThreadPool(Math.max(1, Runtime.getRuntime().availableProcessors() / 4));
		Set<String> names = new HashSet<>();
		for (var source : recordings) {
			String name = uniqueName(names, source.name());
			translators.submit(() -> {
				try {
					prepare(source, name, output, work, options, report).ifPresent(scheduler::add);
				} finally {
					if (preparing.decrementAndGet() == 0) {
						scheduler.doneAdding();
					}
				}
			});
		}
		if (recordings.isEmpty()) {
			scheduler.doneAdding();
		}
		translators.shutdown();
		new WorkerPool(options, launch, device, work, report, scheduler).run();
		translators.awaitTermination(1, TimeUnit.MINUTES);
		reportLeftOver(scheduler, report);
		report.write(output);
		PauseMarker.update(output, report, options.resumeCommand(), scheduler.freeBytes());
		return !report.anyFailed();
	}

	/** Jobs that never started because their episode would not fit: pending for the next run. */
	private static void reportLeftOver(JobScheduler scheduler, RunReport report) {
		for (JobScheduler.Planned planned : scheduler.waiting()) {
			report.pending(planned.job(), String.format(java.util.Locale.ROOT, "not enough free disk space (needs about %.1f GB)",
				scheduler.estimate(planned) / (double) (1L << 30)));
		}
		if (report.anyPending()) {
			EncoderLog.LOGGER.warn("Encoding PAUSED: the output disk is full; see {}", PauseMarker.FILE);
		}
	}

	/** The job for one recording, translating it first if it was recorded with another protocol. */
	private static Optional<JobScheduler.Planned> prepare(RecordingScanner.Input selection, String name, Path output, Path work, EncodeOptions options,
														  RunReport report) {
		Path input = selection.path();
		Path episode = output.resolve(name);
		String source = input.toAbsolutePath().toString();
		try {
			if (name.isBlank() || name.equals(".") || name.equals("..") || name.equals(WORK_DIR)) {
				throw new IOException("Invalid episode name for " + source);
			}
			if (!clearForEncoding(episode, name, options, report)) {
				return Optional.empty();
			}
			Recording recording = Recording.open(input);
			McrecHeader header;
			try (RecordingReader reader = recording.reader()) {
				header = reader.header();
			}
			double seconds;
			var clip = selection.clip();
			if (clip == null) {
				seconds = SizeEstimate.capturedSeconds(recording, header, options.config());
			} else {
				if (!clipMatchesHeader(clip, header)) {
					throw new IOException("Clip does not match the recording");
				}
				seconds = SizeEstimate.capturedSeconds((clip.endMicros() - clip.startMicros()) / 1e6, options.config());
			}
			Path playable = nativeRecording(recording, header, work, name, options.config().via);
			Job job = new Job(name, playable.toString(), source, episode.toString(), options.config(), clip);
			return Optional.of(new JobScheduler.Planned(job, seconds));
		} catch (Exception e) {
			report.failed(name, source, "could not prepare: " + e.getMessage());
			return Optional.empty();
		}
	}

	/**
	 * Whether the recording still needs encoding; deletes what an interrupted run left of its episode.
	 * A complete episode is skipped (unless forced), a folder that is not an episode is never touched.
	 */
	private static boolean clearForEncoding(Path episode, String name, EncodeOptions options, RunReport report) throws IOException {
		switch (EpisodeFolder.of(episode, options.config())) {
			case COMPLETE -> {
				if (!options.force()) {
					report.skipped(name);
					return false;
				}
			}
			case UNFINISHED -> {
				EncoderLog.LOGGER.info("{}: deleting the unfinished episode an earlier run left", name);
				WorkerProfile.deleteRecursively(episode);
			}
			case FOREIGN -> throw new IOException(episode + " exists and is not an episode folder; not overwriting it");
			case ABSENT -> {
			}
		}
		return true;
	}

	private static Path nativeRecording(Recording recording, McrecHeader header, Path work, String name, ViaConfig via) throws IOException {
		Path cacheDir = RecordingTranslator.resolveCacheDir(via, work.resolve("native"));
		Path translated = via.cacheDir != null && !via.cacheDir.isBlank()
			? RecordingTranslator.cacheTarget(cacheDir, recording.path())
			: cacheDir.resolve(name + ".mcrec");
		long started = System.nanoTime();
		RecordingTranslator.Translated res = RecordingTranslator.ensureNative(recording, header, translated, work.resolve("via"), via);
		if (res.translated() && !res.cached() && res.result() != null) {
			EncoderLog.LOGGER.info("Translated {} from {} ({} packets, {} untranslatable) in {} s", recording.baseName(), header.minecraftVersion(),
				res.result().packetsIn(), res.result().failed(), Math.round((System.nanoTime() - started) / 1e9));
			res.result().warnings().forEach(w -> EncoderLog.LOGGER.warn("  {}: {}", recording.baseName(), w));
		}
		return res.playable();
	}

	static boolean clipMatchesHeader(RecordingClip clip, McrecHeader header) {
		if (clip.connection() == null || clip.startMicros() < header.segmentStartMicros()) {
			return false;
		}
		String connectionId = nonBlankString(header.json(), "connectionId");
		if (connectionId != null) {
			return clip.connection().equals(connectionId);
		}
		String sessionId = nonBlankString(header.json(), "sessionId");
		if (sessionId != null && clip.connection().equals(sessionId)) {
			return true;
		}
		return clip.connection().startsWith("file:");
	}

	private static @Nullable String nonBlankString(JsonObject json, String key) {
		JsonElement el = json.get(key);
		if (el == null || el.isJsonNull()) {
			return null;
		}
		String value = el.getAsString();
		return value.isBlank() ? null : value;
	}

	private static synchronized String uniqueName(Set<String> taken, String base) {
		String name = base;
		for (int i = 2; !taken.add(name); i++) {
			name = base + "-" + i;
		}
		return name;
	}
}
