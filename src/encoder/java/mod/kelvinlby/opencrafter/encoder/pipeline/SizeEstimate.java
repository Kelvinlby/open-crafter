package mod.kelvinlby.opencrafter.encoder.pipeline;

import mod.kelvinlby.opencrafter.encoder.config.EncodeConfig;
import mod.kelvinlby.opencrafter.encoder.format.McrecHeader;
import mod.kelvinlby.opencrafter.encoder.format.Recording;

import java.io.IOException;

/**
 * How much disk an episode will take, before it is encoded: the captured replay time times a byte
 * rate. The rate starts from a deliberately high guess per stream and pixel and is then replaced by
 * the highest rate measured on finished episodes (plus a margin).
 */
final class SizeEstimate {
	/** Upper-end bytes per pixel and frame, measured at 854×480: RGB (HEVC 4:4:4, QP 8), f16 optical flow, occlusion bits. */
	private static final double RGB_BYTES_PER_PIXEL = 0.35;
	private static final double OPTICAL_FLOW_BYTES_PER_PIXEL = 0.65;
	private static final double OCCLUSION_BYTES_PER_PIXEL = 0.02;
	/**
	 * Not measured yet, guessed high: f16 depth is one smooth channel (sky compresses to nothing),
	 * f16 scene flow three channels that are exactly 0 wherever nothing moves.
	 */
	private static final double DEPTH_BYTES_PER_PIXEL = 0.5;
	private static final double SCENE_FLOW_BYTES_PER_PIXEL = 0.3;
	/** Metadata (frames.jsonl.zst) and container overhead per frame. */
	private static final double FRAME_OVERHEAD_BYTES = 2_000;
	/** Recorded bytes per second of a session at its least dense (only used when a recording does not say how long it is). */
	private static final double MIN_RECORDING_BYTES_PER_SECOND = 10_000;
	/** Headroom on the measured rate: one episode can be busier than every one before it. */
	static final double MEASURED_MARGIN = 1.15;

	private SizeEstimate() {
	}

	/** Seconds of the recording the episode will cover (respecting {@code startSeconds} / {@code maxSeconds}). */
	static double capturedSeconds(Recording recording, McrecHeader header, EncodeConfig config) throws IOException {
		var duration = recording.durationMillis(header);
		double seconds = duration.isPresent()
			? duration.getAsLong() / 1000.0
			: recording.storedBytes() / MIN_RECORDING_BYTES_PER_SECOND;
		return capturedSeconds(seconds, config);
	}

	static double capturedSeconds(double recordingSeconds, EncodeConfig config) {
		double seconds = Math.max(0, recordingSeconds - config.startSeconds);
		return config.maxSeconds > 0 ? Math.min(seconds, config.maxSeconds) : seconds;
	}

	/** The rate to assume before any episode was measured: bytes per second of captured replay time. */
	static double initialBytesPerSecond(EncodeConfig config) {
		double pixels = (double) config.width * config.height;
		double perFrame = FRAME_OVERHEAD_BYTES;
		for (String stream : config.streams) {
			perFrame += pixels * switch (stream) {
				case "rgb" -> RGB_BYTES_PER_PIXEL;
				case "optical_flow" -> OPTICAL_FLOW_BYTES_PER_PIXEL;
				case "scene_flow" -> SCENE_FLOW_BYTES_PER_PIXEL;
				case "depth" -> DEPTH_BYTES_PER_PIXEL;
				case "flow_occluded" -> OCCLUSION_BYTES_PER_PIXEL;
				default -> OPTICAL_FLOW_BYTES_PER_PIXEL;
			};
		}
		return perFrame * config.fps;
	}

	static long bytes(double capturedSeconds, double bytesPerSecond) {
		return (long) Math.ceil(capturedSeconds * bytesPerSecond);
	}
}
