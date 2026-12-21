package mod.kelvinlby.opencrafter.encoder.quality;

import mod.kelvinlby.opencrafter.encoder.quality.Activity.Sample;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static mod.kelvinlby.opencrafter.encoder.quality.Activity.SECOND;

/** Disjoint, half-open time ranges in the same clock as replay.recording_micros. */
final class QualityFilter {
	static final String KEEP = "keep";
	private static final int WINDOW = 60;

	record Range(long startMicros, long endMicros, String reason) {
		long duration() {
			return endMicros - startMicros;
		}
	}

	static List<Range> classify(Activity activity, long end) {
		long until = activity.playableEnd(end);
		long start = activity.loaded;
		int count = Math.toIntExact(Math.ceilDiv(until - start, SECOND));
		List<Sample> samples = activity.samples.subList(0, count);
		String[] labels = new String[count];
		Arrays.fill(labels, KEEP);
		checkSamples(samples, labels);
		// Slide by five seconds and check the final window even for an uneven length.
		for (int i = WINDOW; i <= count; i = Math.min(count, i + 5)) {
			String reason = repetition(samples.subList(i - WINDOW, i));
			if (reason != null) mark(labels, i - WINDOW, i, reason);
			if (i == count) break;
		}
		for (int i = 180; i <= count; i = Math.min(count, i + 15)) {
			List<Sample> route = samples.subList(i - 180, i);
			if (repeatedTask(route)) {
				mark(labels, i - 180, i, "repeated_actions");
			} else if (route.stream().filter(s -> s.path > 0.15).count() >= 120) {
				if (revisitsPath(route, 21)) mark(labels, i - 180, i, "repeated_path");
				else if (periodicSpeed(route)) mark(labels, i - 180, i, "speed_cycle");
			}
			if (i == count) break;
		}
		return ranges(samples, labels, start, until, end);
	}

	private static List<Range> ranges(List<Sample> samples, String[] labels, long start, long until, long end) {
		int count = samples.size();
		List<Range> ranges = new ArrayList<>();
		if (start == until) ranges.add(new Range(start, until, "no_play_time"));
		for (int i = 0, j; i < count; i = j) {
			j = i + 1;
			while (j < count && labels[j].equals(labels[i])) j++;
			long from = start + i * SECOND, to = Math.min(until, start + j * SECOND);
			String reason = labels[i];
			if (reason.equals(KEEP) && to - from < 5 * SECOND) reason = "fragment";
			if (reason.equals(KEEP) && samples.subList(i, j).stream().allMatch(Sample::quiet)) reason = "idle";
			ranges.add(new Range(from, to, reason));
		}
		if (until < end) ranges.add(new Range(until, end, "death_screen"));
		return ranges;
	}

	private static void checkSamples(List<Sample> samples, String[] labels) {
		int quiet = 0;
		for (int i = 0; i < samples.size(); i++) {
			Sample s = samples.get(i);
			if (s.corrections >= 4 || s.path > 150) {
				labels[i] = "movement_discontinuity";
			} else if (i < samples.size() - 1 && s.ticks == 0) {
				labels[i] = "missing_ticks";
			}
			if (!s.quiet()) {
				if (i - quiet >= 30) mark(labels, quiet, i, "idle");
				quiet = i + 1;
			}
		}
		if (quiet == 0 || samples.size() - quiet >= 30) mark(labels, quiet, samples.size(), "idle");
	}

	private static void mark(String[] labels, int from, int to, String reason) {
		for (int i = from; i < to; i++) {
			if (labels[i].equals(KEEP)) labels[i] = reason;
		}
	}

	private static String repetition(List<Sample> window) {
		int kinds = 0, actions = 0, acting = 0, keys = 0, moving = 0, quiet = 0, ticks = 0;
		int flood = 0, spinning = 0;
		double turn = 0, path = 0;
		for (Sample s : window) {
			kinds |= s.kinds;
			actions += s.actions;
			keys += s.keys;
			ticks += s.ticks;
			if (s.actions > 0) acting++;
			if (s.path > 0.15) moving++;
			if (s.quiet()) quiet++;
			if (s.actions >= 40) flood++;
			if (s.turn > 720) spinning++;
			path += s.path;
			turn += s.turn;
		}
		if (ticks < 600 || ticks > 1800) return "abnormal_tick_rate";
		if (spinning >= 45 || constantTurn(window)) return "camera_spin";
		if (flood >= 45) return "action_flood";
		int variety = Integer.bitCount(kinds);
		boolean stationary = path < 3;
		if (quiet >= 45 && variety <= 2 && periodicBursts(window)) return "periodic_bursts";
		if (stationary && turn < 10 && actions <= 2) return "idle";
		if (stationary && turn < 30 && variety <= 2 && kinds != 128 && acting >= 3) return "repeated_actions";
		if (stationary && turn < 10 && keys >= 30) return "unresponsive_controls";
		if (actions >= 20 && acting >= 15 && (stationary || turn < 10 || variety <= 2)) {
			if (regularActions(window, actions)) return "repeated_actions";
		}
		if (moving < 40 || path < 10) return null;
		double displacement = window.getFirst().distance(window.getLast());
		if (turn < 8 && keys <= 3 && moving >= 55 && displacement > path * 0.93) return "fixed_travel";
		if (displacement < path * 0.25 && (actions <= 4 || variety <= 2) && revisitsPath(window, 1)) {
			return "repeated_path";
		}
		if (moving >= 55 && periodicSpeed(window)) return "speed_cycle";
		return null;
	}

	/** A stationary farm can have variable aim and timing. During travel require both
	 * a dominant action combination and a regular cadence. Leave menu work alone. */
	private static boolean repeatedTask(List<Sample> route) {
		int active = 0, moving = 0, dominant = 0;
		int[] counts = new int[256];
		double path = 0;
		for (Sample s : route) {
			path += s.path;
			if (s.path > 0.15) moving++;
			if (s.actions == 0) continue;
			active++;
			if (++counts[s.kinds] > counts[dominant]) dominant = s.kinds;
		}
		if (active < 30 || dominant == 0 || dominant == 128 || counts[dominant] < 0.9 * active) return false;
		if (moving <= 10 && active >= 60) return true;
		if (path < 1800 || moving < 165) return false;
		int last = -1, regular = 0;
		double period = 180.0 / active;
		for (int i = 0; i < route.size(); i++) {
			if (route.get(i).actions == 0) continue;
			if (last >= 0 && Math.abs(i - last - period) <= 1) regular++;
			last = i;
		}
		return regular >= 0.9 * (active - 1);
	}

	/** Compare degrees per tick to tolerate network jitter at one-second boundaries. */
	private static boolean constantTurn(List<Sample> window) {
		double[] rates = new double[window.size()];
		for (int i = 0; i < window.size(); i++) {
			Sample s = window.get(i);
			rates[i] = s.turn / Math.max(1, s.ticks);
		}
		Arrays.sort(rates);
		double median = rates[rates.length / 2];
		return median >= 1 && rates[5] >= median * 0.95 && rates[rates.length - 6] <= median * 1.05;
	}

	/** Repeated acceleration cycles can cover new terrain on each pass. Require a trough
	 * before the autocorrelation peak so that a single gradual speed change cannot qualify. */
	private static boolean periodicSpeed(List<Sample> route) {
		int n = route.size();
		double[] speed = new double[n];
		double sum = 0;
		for (int i = 0; i < n; i++) {
			speed[i] = route.get(i).path;
			sum += speed[i];
		}
		double mean = sum / n;
		if (mean < 2) return false;
		double energy = 0;
		for (int i = 0; i < n; i++) {
			speed[i] -= mean;
			energy += speed[i] * speed[i];
		}
		if (energy < n * Math.pow(0.15 * mean, 2)) return false;
		boolean trough = false;
		for (int lag = 1; lag <= n / 3; lag++) {
			double product = 0, power = 0;
			for (int i = lag; i < n; i++) {
				double a = speed[i], b = speed[i - lag];
				product += a * b;
				power += a * a + b * b;
			}
			if (product <= 0) trough = true;
			if (lag >= 3 && trough && 2 * product > 0.85 * power) return true;
		}
		return false;
	}

	/** Mostly idle except for at least three equally spaced bursts of input or movement. */
	private static boolean periodicBursts(List<Sample> window) {
		int[] starts = new int[window.size()];
		int count = 0;
		for (int i = 0; i < window.size(); i++) {
			if (window.get(i).quiet() || (i > 0 && !window.get(i - 1).quiet())) continue;
			starts[count++] = i;
		}
		if (count < 3 || starts[count - 1] - starts[0] < 30) return false;
		double period = (starts[count - 1] - starts[0]) / (double) (count - 1);
		for (int i = 1; i < count - 1; i++) {
			if (Math.abs(starts[i] - starts[0] - period * i) > 1) return false;
		}
		return true;
	}

	/** A stable packet rate, allowing for packets near a second boundary. */
	private static boolean regularActions(List<Sample> window, int actions) {
		double rate = (double) actions / WINDOW;
		int matches = 0;
		for (Sample s : window) {
			if (s.actions > 0 && Math.abs(s.actions - rate) <= Math.max(0.5, rate * 0.2)) matches++;
		}
		return matches >= 51;
	}

	/** At least three laps, with 90% of endpoints within one block of the prior lap. */
	private static boolean revisitsPath(List<Sample> window, int minPeriod) {
		for (int period = minPeriod; period <= window.size() / 3; period++) {
			int misses = 0;
			for (int i = period; i < window.size(); i++) {
				if (window.get(i).distance(window.get(i - period)) > 1) {
					if (++misses > (window.size() - period) / 10) break;
				}
			}
			if (misses <= (window.size() - period) / 10) return true;
		}
		return false;
	}
}
