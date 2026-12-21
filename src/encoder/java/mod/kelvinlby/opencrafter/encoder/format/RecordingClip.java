package mod.kelvinlby.opencrafter.encoder.format;

/** A single continuous interval on the recorder's connection clock, excluding its end. */
public record RecordingClip(String source, String connection, long startMicros, long endMicros) {
	public RecordingClip {
		if (source == null || !source.endsWith(".mcrec") || connection == null || connection.isBlank()
			|| startMicros < 0 || endMicros <= startMicros) {
			throw new IllegalArgumentException("Invalid recording clip");
		}
	}

	public boolean contains(long micros) {
		return micros >= startMicros && micros < endMicros;
	}
}
