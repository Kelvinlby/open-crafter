package mod.kelvinlby.opencrafter.client.vision.record;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;

/**
 * All moving geometry recorded for one captured frame, by submit key, plus which objects settled
 * on world geometry in it (see {@link MotionRecorder#beginWorldObject}).
 */
public final class FrameGeometry {
	private final Map<SubmitKey, GeometryRecord> records = new HashMap<>();
	/** Owners whose geometry sits exactly on world geometry this frame and leaves it there when it vanishes. */
	private final Set<Object> settled = new HashSet<>();

	public GeometryRecord recordFor(SubmitKey key) {
		return records.computeIfAbsent(key, ignored -> new GeometryRecord(key.phase()));
	}

	public GeometryRecord get(SubmitKey key) {
		return records.get(key);
	}

	public void forEach(BiConsumer<SubmitKey, GeometryRecord> action) {
		records.forEach(action);
	}

	/** {@code owner}'s geometry coincides with the world's this frame (a flying block on its target). */
	public void noteSettled(Object owner) {
		settled.add(owner);
	}

	public boolean isSettled(Object owner) {
		return settled.contains(owner);
	}
}
