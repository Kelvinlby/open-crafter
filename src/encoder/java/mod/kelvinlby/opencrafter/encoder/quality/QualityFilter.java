package mod.kelvinlby.opencrafter.encoder.quality;

import mod.kelvinlby.opencrafter.encoder.config.QualityConfig;
import mod.kelvinlby.opencrafter.encoder.quality.Activity.Sample;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static mod.kelvinlby.opencrafter.encoder.quality.Activity.SECOND;

/** Disjoint, half-open time ranges in the same clock as replay.recording_micros. */
final class QualityFilter {
	static final String KEEP = "keep";

	record Range(long startMicros, long endMicros, String reason) {
		long duration() {
			return endMicros - startMicros;
		}
	}

	static List<Range> classify(Activity activity, long end) {
		return classify(activity, end, new QualityConfig());
	}

	static List<Range> classify(Activity activity, long end, QualityConfig config) {
		config.validated();
		long until = activity.playableEnd(end);
		long start = activity.loaded;
		int count = Math.toIntExact(Math.ceilDiv(until - start, SECOND));
		List<Sample> samples = activity.samples.subList(0, count);
		String[] labels = new String[count];
		Arrays.fill(labels, KEEP);
		checkSamples(samples, labels, config);

		int window = config.windowSeconds;
		int step = config.windowStepSeconds;
		// Slide by step seconds and check the final window even for an uneven length.
		for (int i = window; i <= count; i = Math.min(count, i + step)) {
			String reason = repetition(samples.subList(i - window, i), config);
			if (reason != null) mark(labels, i - window, i, reason);
			if (i == count) break;
		}

		int routeWindow = config.routeWindowSeconds;
		int routeStep = Math.max(1, routeWindow / 12);
		int routeMovingMin = (int) Math.round(routeWindow * (120.0 / 180.0));
		for (int i = routeWindow; i <= count; i = Math.min(count, i + routeStep)) {
			List<Sample> route = samples.subList(i - routeWindow, i);
			if (repeatedTask(route, config)) {
				mark(labels, i - routeWindow, i, "repeated_actions");
			} else if (route.stream().filter(s -> s.path > 0.15).count() >= routeMovingMin) {
				if (config.checkLoops && revisitsPath(route, 21, config)) {
					mark(labels, i - routeWindow, i, "repeated_path");
				} else if (config.checkPeriodicSpeed && periodicSpeed(route, config)) {
					mark(labels, i - routeWindow, i, "speed_cycle");
				}
			}
			if (i == count) break;
		}
		return ranges(samples, labels, start, until, end, config);
	}

	static boolean isQuiet(Sample s, QualityConfig config) {
		return s.path < config.quietPathBlocks && s.turn < config.quietTurnDegrees && s.keys == 0 && s.actions == 0;
	}

	private static List<Range> ranges(List<Sample> samples, String[] labels, long start, long until, long end, QualityConfig config) {
		int count = samples.size();
		List<Range> ranges = new ArrayList<>();
		if (start == until) ranges.add(new Range(start, until, "no_play_time"));
		long minClipMicros = config.minClipSeconds * SECOND;
		for (int i = 0, j; i < count; i = j) {
			j = i + 1;
			while (j < count && labels[j].equals(labels[i])) j++;
			long from = start + i * SECOND, to = Math.min(until, start + j * SECOND);
			String reason = labels[i];
			if (reason.equals(KEEP) && to - from < minClipMicros) reason = "fragment";
			if (config.checkIdle && reason.equals(KEEP) && samples.subList(i, j).stream().allMatch(s -> isQuiet(s, config))) reason = "idle";
			ranges.add(new Range(from, to, reason));
		}
		if (until < end) ranges.add(new Range(until, end, "death_screen"));
		return ranges;
	}

	private static void checkSamples(List<Sample> samples, String[] labels, QualityConfig config) {
		int quiet = 0;
		for (int i = 0; i < samples.size(); i++) {
			Sample s = samples.get(i);
			if (config.checkDiscontinuity && (s.corrections >= config.maxServerCorrectionsPerSecond || s.path > config.maxPathPerSecond)) {
				labels[i] = "movement_discontinuity";
			} else if (config.checkTickRate && i < samples.size() - 1 && s.ticks == 0) {
				labels[i] = "missing_ticks";
			}
			if (config.checkIdle && !isQuiet(s, config)) {
				if (i - quiet >= config.idleCutSeconds) mark(labels, quiet, i, "idle");
				quiet = i + 1;
			}
		}
		if (config.checkIdle && (quiet == 0 || samples.size() - quiet >= config.idleCutSeconds)) {
			mark(labels, quiet, samples.size(), "idle");
		}
	}

	private static void mark(String[] labels, int from, int to, String reason) {
		for (int i = from; i < to; i++) {
			if (labels[i].equals(KEEP)) labels[i] = reason;
		}
	}

	private static String repetition(List<Sample> window, QualityConfig config) {
		int n = window.size();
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
			if (isQuiet(s, config)) quiet++;
			if (s.actions >= config.actionFloodPerSecond) flood++;
			if (s.turn > config.extremeTurnDegPerSecond) spinning++;
			path += s.path;
			turn += s.turn;
		}
		int threeQuarters = (int) Math.round(n * 0.75);
		if (config.checkTickRate && (ticks < config.minTicksPerWindow || ticks > config.maxTicksPerWindow)) {
			return "abnormal_tick_rate";
		}
		if (config.checkSpin && (spinning >= threeQuarters || constantTurn(window, config))) {
			return "camera_spin";
		}
		if (config.checkActionFlood && flood >= threeQuarters) {
			return "action_flood";
		}
		int variety = Integer.bitCount(kinds);
		boolean stationary = path < 3;
		if (config.checkIdle && quiet >= threeQuarters && variety <= 2 && periodicBursts(window, config)) {
			return "periodic_bursts";
		}
		if (config.checkIdle && stationary && turn < 10 && actions <= 2) {
			return "idle";
		}
		if (config.checkRegularActions && stationary && turn < 30 && variety <= 2 && kinds != 128 && acting >= 3) {
			return "repeated_actions";
		}
		if (config.checkIdle && stationary && turn < 10 && keys >= 30) {
			return "unresponsive_controls";
		}
		if (config.checkRegularActions && actions >= 20 && acting >= 15 && (stationary || turn < 10 || variety <= 2)) {
			if (regularActions(window, actions)) return "repeated_actions";
		}
		int movingMin = (int) Math.round(n * (40.0 / 60.0));
		if (moving < movingMin || path < 10) return null;
		int movingHigh = (int) Math.round(n * (55.0 / 60.0));
		double displacement = window.getFirst().distance(window.getLast());
		if (config.checkLoops && turn < 8 && keys <= 3 && moving >= movingHigh && displacement > path * 0.93) {
			return "fixed_travel";
		}
		if (config.checkLoops && displacement < path * 0.25 && (actions <= 4 || variety <= 2) && revisitsPath(window, 1, config)) {
			return "repeated_path";
		}
		if (config.checkPeriodicSpeed && moving >= movingHigh && periodicSpeed(window, config)) {
			return "speed_cycle";
		}
		return null;
	}

	/** A stationary farm can have variable aim and timing. During travel require both
	 * a dominant action combination and a regular cadence. Leave menu work alone. */
	private static boolean repeatedTask(List<Sample> route, QualityConfig config) {
		if (!config.checkStationaryFarming && !config.checkRegularActions) {
			return false;
		}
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
		if (config.checkStationaryFarming && moving <= 10 && active >= 60) return true;
		if (!config.checkRegularActions) return false;
		if (path < 1800 || moving < 165) return false;
		int last = -1, regular = 0;
		double period = (double) route.size() / active;
		for (int i = 0; i < route.size(); i++) {
			if (route.get(i).actions == 0) continue;
			if (last >= 0 && Math.abs(i - last - period) <= 1) regular++;
			last = i;
		}
		return regular >= 0.9 * (active - 1);
	}

	/** Compare degrees per tick to tolerate network jitter at one-second boundaries. */
	private static boolean constantTurn(List<Sample> window, QualityConfig config) {
		int n = window.size();
		if (n < 12) return false;
		double[] rates = new double[n];
		for (int i = 0; i < n; i++) {
			Sample s = window.get(i);
			rates[i] = s.turn / Math.max(1, s.ticks);
		}
		Arrays.sort(rates);
		double median = rates[n / 2];
		int edge = Math.min(5, n / 10);
		return median >= config.constantTurnMinDegPerTick
			&& rates[edge] >= median * 0.95
			&& rates[n - 1 - edge] <= median * 1.05;
	}

	/** Repeated acceleration cycles can cover new terrain on each pass. Require a trough
	 * before the autocorrelation peak so that a single gradual speed change cannot qualify. */
	private static boolean periodicSpeed(List<Sample> route, QualityConfig config) {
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
			if (lag >= 3 && trough && 2 * product > config.periodicSpeedAutocorr * power) return true;
		}
		return false;
	}

	/** Mostly idle except for at least three equally spaced bursts of input or movement. */
	private static boolean periodicBursts(List<Sample> window, QualityConfig config) {
		int[] starts = new int[window.size()];
		int count = 0;
		for (int i = 0; i < window.size(); i++) {
			if (isQuiet(window.get(i), config) || (i > 0 && !isQuiet(window.get(i - 1), config))) continue;
			starts[count++] = i;
		}
		if (count < 3 || starts[count - 1] - starts[0] < window.size() / 2) return false;
		double period = (starts[count - 1] - starts[0]) / (double) (count - 1);
		for (int i = 1; i < count - 1; i++) {
			if (Math.abs(starts[i] - starts[0] - period * i) > 1) return false;
		}
		return true;
	}

	/** A stable packet rate, allowing for packets near a second boundary. */
	private static boolean regularActions(List<Sample> window, int actions) {
		double rate = (double) actions / window.size();
		int matches = 0;
		for (Sample s : window) {
			if (s.actions > 0 && Math.abs(s.actions - rate) <= Math.max(0.5, rate * 0.2)) matches++;
		}
		return matches >= Math.round(window.size() * 0.85);
	}

	/** At least three laps, with {@code loopMatchRatio} of endpoints within {@code loopToleranceBlocks} of the prior lap. */
	private static boolean revisitsPath(List<Sample> window, int minPeriod, QualityConfig config) {
		for (int period = minPeriod; period <= window.size() / 3; period++) {
			int allowedMisses = (int) Math.floor((window.size() - period) * (1.0 - config.loopMatchRatio) + 1e-9);
			int misses = 0;
			for (int i = period; i < window.size(); i++) {
				if (window.get(i).distance(window.get(i - period)) > config.loopToleranceBlocks) {
					if (++misses > allowedMisses) break;
				}
			}
			if (misses <= allowedMisses) return true;
		}
		return false;
	}
}
