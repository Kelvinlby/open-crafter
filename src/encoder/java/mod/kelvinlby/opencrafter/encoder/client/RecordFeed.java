package mod.kelvinlby.opencrafter.encoder.client;

import mod.kelvinlby.opencrafter.encoder.format.Phase;
import mod.kelvinlby.opencrafter.encoder.format.Rec;
import mod.kelvinlby.opencrafter.encoder.format.RecordingReader;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.IntSupplier;

/**
 * The recording as the replay consumes it, on the recorded client's clock:
 * <ul>
 *   <li>S2C packets come due when the client received them: server send time plus the one-way delay;</li>
 *   <li>the client's C2S play packets are grouped into its ticks, each due when that tick ran
 *   ({@link TickSchedule}), which is earlier than the server received it, so the feed reads ahead.</li>
 * </ul>
 * Filtered C2S records stay encoded until the client has the registries to decode them.
 */
final class RecordFeed implements AutoCloseable {
	/** How far past the replay time records are read (covers the schedule's look-back on C2S). */
	private static final long READ_AHEAD_MICROS = 3_000_000;
	private static final long INITIAL_TERRAIN_MICROS = 1_000_000;
	private static final int INITIAL_CHUNKS = 9;

	private final RecordingReader reader;
	private final TickSchedule ticks = new TickSchedule();
	private final int tickEndId;
	private final int playerLoadedId;
	private final long s2cDelayMicros;
	private final ArrayDeque<Rec> s2c = new ArrayDeque<>();
	private final List<Rec> building = new ArrayList<>();
	private @Nullable Rec next;
	private long loadedMicros = -1;
	private long gaps;

	RecordFeed(RecordingReader reader, int tickEndId, int playerLoadedId, long s2cDelayMicros) throws IOException {
		this.reader = reader;
		this.tickEndId = tickEndId;
		this.playerLoadedId = playerLoadedId;
		this.s2cDelayMicros = s2cDelayMicros;
		this.next = reader.next();
	}

	/** Nothing left to read, deliver or apply. */
	boolean exhausted() {
		return next == null && building.isEmpty() && s2c.isEmpty() && ticks.isEmpty();
	}

	/** When the recorded client finished loading the world, -1 if not read yet. */
	long loadedMicros() {
		return loadedMicros;
	}

	/** Reads records up to {@code micros} plus the read-ahead. */
	void readAhead(long micros) throws IOException {
		while (next != null && next.timeMicros() <= micros + READ_AHEAD_MICROS) {
			take();
		}
		if (!building.isEmpty() && (next == null || building.getFirst().timeMicros() <= micros)) {
			finishTick();
		}
	}

	/**
	 * Feed the bootstrap directly. Via may synthesize PlayerLoaded before even the initial
	 * position and terrain arrive. Waiting for the client at that point deadlocks until its
	 * 30 second timeout. Start the replay clock once both the marker and terrain are present.
	 */
	void load(Consumer<Rec> sink, IntSupplier chunks) throws IOException {
		while (next != null) {
			Rec rec = next;
			next = reader.next();
			if (rec.gap()) {
				gaps++;
			} else if (!rec.c2s()) {
				sink.accept(rec);
			} else if (loadedMicros < 0 && rec.phase() == Phase.PLAY && rec.packetId() == playerLoadedId) {
				loadedMicros = rec.timeMicros();
				if (chunks.getAsInt() > 0) {
					return;
				}
			} else if (loadedMicros >= 0 && rec.phase() == Phase.PLAY) {
				// Apply inputs sent during terrain loading on the first replay tick.
				collect(rec);
			}
			// A section can need its neighbours to mesh. Allow up to one second of the
			// initial chunk burst for an early marker, without waiting on a short file.
			int count = chunks.getAsInt();
			if (loadedMicros >= 0 && count > 0 && (count >= INITIAL_CHUNKS || next == null
				|| next.timeMicros() - loadedMicros > INITIAL_TERRAIN_MICROS)) {
				loadedMicros = rec.timeMicros();
				return;
			}
		}
		throw new IOException(loadedMicros < 0 ? "Recording ended before PlayerLoaded" : "Recording contains no terrain");
	}

	List<String> warnings() {
		return reader.warnings();
	}

	/** Hands every S2C packet the client had received by {@code micros} to {@code sink}, in order. */
	void deliverS2C(long micros, Consumer<Rec> sink) {
		while (!s2c.isEmpty() && s2c.peekFirst().timeMicros() + s2cDelayMicros <= micros) {
			sink.accept(s2c.pollFirst());
		}
	}

	List<TickGroup> takeTicksUntil(long micros) {
		return ticks.takeUntil(micros);
	}

	List<TickGroup> peekNextTicks(int maxCount) {
		return ticks.peekNext(maxCount);
	}

	long gaps() {
		return gaps;
	}

	private void take() throws IOException {
		Rec rec = next;
		next = reader.next();
		if (rec.gap()) {
			gaps++;
		} else if (!rec.c2s()) {
			s2c.addLast(rec);
		} else if (rec.phase() == Phase.PLAY) {
			collect(rec);
		}
	}

	private void collect(Rec rec) {
		// Filters and dropped packets can remove tick ends. Bound unfinished input even
		// when a recording lacks them entirely, and flush the last partial tick at EOF.
		if (!building.isEmpty() && rec.timeMicros() - building.getFirst().timeMicros() >= 250_000) {
			finishTick();
		}
		building.add(rec);
		if (rec.packetId() == tickEndId) {
			finishTick();
		}
	}

	private void finishTick() {
		ticks.add(new TickGroup(building.getLast().timeMicros(), List.copyOf(building)));
		building.clear();
	}

	@Override
	public void close() throws IOException {
		reader.close();
	}
}
