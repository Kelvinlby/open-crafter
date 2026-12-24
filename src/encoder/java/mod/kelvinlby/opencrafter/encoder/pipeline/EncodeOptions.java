package mod.kelvinlby.opencrafter.encoder.pipeline;

import mod.kelvinlby.opencrafter.encoder.config.EncodeConfig;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Command line of the encoder.
 *
 * <pre>
 * --input PATH      a recording (.tar, .mcrec, session folder) or a folder searched recursively
 * --output DIR      one episode folder per recording is written here
 * --launch FILE     worker launch spec (written by the encoderWorkerLaunch task)
 * --config FILE     capture settings (JSON, see EncodeConfig); defaults otherwise
 * --workers N       parallel worker clients (default: by CPU count, at most 4)
 * --profile DIR     game profile each worker copies (default: the dev client's run/, from the launch spec)
 * --gpu DEVICE      auto, discrete, integrated, cpu or PCI address (Linux)
 * --backend NAME    profile (default), opengl or vulkan
 * --display MODE    offscreen (default), xvfb (private X server), native (visible windows)
 * --retries N       extra attempts for a recording whose worker failed (default 1)
 * --stall-minutes M kill a worker that made no progress for this long (default 10)
 * --force           redo recordings whose episode already exists
 * --reserve-gb G    keep this much of the output disk free; recordings whose estimated episode does
 *                   not fit wait, and when none fits the run pauses (default 20)
 * --resume-command  the command that started this run, written into the pause marker
 * </pre>
 */
public record EncodeOptions(Path launch, List<Path> inputs, Path output, EncodeConfig config, int workers, Path profile,
							Display display, int retries, int stallMinutes, boolean force, long reserveBytes, String resumeCommand) {
	private static final long GB = 1L << 30;
	private static final Set<String> ALLOWED_OPTIONS = Set.of(
		"--launch", "--input", "--output", "--config", "--workers", "--profile", "--gpu", "--backend",
		"--display", "--retries", "--stall-minutes", "--force", "--reserve-gb", "--resume-command"
	);

	public enum Display { OFFSCREEN, XVFB, NATIVE }

	public static EncodeOptions parse(String[] argv) throws IOException {
		CliArgs cli = CliArgs.parse(argv, Set.of("--force"));
		cli.requireOnly(ALLOWED_OPTIONS);

		String launchVal = cli.optional("--launch", null);
		String outputVal = cli.optional("--output", null);
		List<Path> inputs = cli.allPaths("--input");
		if (launchVal == null || outputVal == null || inputs.isEmpty()) {
			throw new IllegalArgumentException("Need --launch, --input and --output");
		}
		String configVal = cli.optional("--config", null);
		EncodeConfig config = configVal != null ? EncodeConfig.load(Path.of(configVal)) : new EncodeConfig();
		String gpu = cli.optional("--gpu", null);
		String backend = cli.optional("--backend", null);
		if (gpu != null) {
			config.gpu = gpu;
		}
		if (backend != null) {
			config.backend = backend.toLowerCase(Locale.ROOT);
		}
		config.validated();

		String profileVal = cli.optional("--profile", null);
		Display display = Display.valueOf(cli.optional("--display", "OFFSCREEN").toUpperCase(Locale.ROOT));
		int workers = cli.optionalInt("--workers", defaultWorkers());
		int retries = cli.optionalInt("--retries", 1);
		int stall = cli.optionalInt("--stall-minutes", 10);
		boolean force = cli.hasFlag("--force");
		long reserveGb = cli.optionalLong("--reserve-gb", 20L);
		String resumeCommand = cli.optional("--resume-command", "");

		return new EncodeOptions(Path.of(launchVal), inputs, Path.of(outputVal), config, Math.max(1, workers),
			profileVal != null ? Path.of(profileVal) : null, display, Math.max(0, retries), Math.max(1, stall),
			force, Math.max(0, reserveGb) * GB, resumeCommand);
	}

	/** The same options with {@code profile} filled in if none was given. */
	public EncodeOptions withDefaultProfile(Path defaultProfile) {
		return profile != null ? this : new EncodeOptions(launch, inputs, output, config, workers, defaultProfile, display, retries, stallMinutes, force, reserveBytes, resumeCommand);
	}

	public EncodeOptions withConfig(EncodeConfig resolved) {
		return new EncodeOptions(launch, inputs, output, resolved, workers, profile, display, retries, stallMinutes, force, reserveBytes, resumeCommand);
	}

	/** Each worker is a whole game (several busy threads): about one per three cores, at most four. */
	private static int defaultWorkers() {
		return Math.clamp(Runtime.getRuntime().availableProcessors() / 3, 1, 4);
	}
}
