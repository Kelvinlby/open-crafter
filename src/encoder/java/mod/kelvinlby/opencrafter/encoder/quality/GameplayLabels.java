package mod.kelvinlby.opencrafter.encoder.quality;

import mod.kelvinlby.opencrafter.encoder.config.LabelConfig;
import mod.kelvinlby.opencrafter.encoder.format.RecordingClip;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;

import static mod.kelvinlby.opencrafter.encoder.quality.Activity.SECOND;

/** Weak supervision for one retained clip. No window or interpolation crosses a cut. */
final class GameplayLabels {
	enum Label { traveling, building, combat }
	enum Evidence {
		movement(Label.traveling, true), placement(Label.building, true), fight(Label.combat, true),
		blockWork(Label.building, false), slightMotion(Label.traveling, false),
		context(null, false), clipPrior(null, false), noSignal(Label.traveling, false);

		final Label label;
		final boolean supported;

		Evidence(Label label, boolean supported) {
			this.label = label;
			this.supported = supported;
		}
	}

	record Span(long startMicros, long endMicros, Label label, Evidence evidence, boolean supported) {
		long duration() {
			return endMicros - startMicros;
		}
	}

	record Row(RecordingClip clip, Label dominant, long supportedMicros, List<Span> spans) {}

	private static final class Bin {
		int combat, placements, digging;
		double path;
	}

	static Row classify(RecordingClip clip, Activity activity, GameplayEvents events) {
		return classify(clip, activity, events, new LabelConfig());
	}

	static Row classify(RecordingClip clip, Activity activity, GameplayEvents events, LabelConfig config) {
		config.validated();
		long start = clip.startMicros();
		long offset = start - activity.loaded;
		if (activity.loaded < 0 || offset < 0) {
			throw new IllegalArgumentException("Clip starts before the player loaded");
		}
		if (config.requireSecondAlignedClips && offset % SECOND != 0) {
			throw new IllegalArgumentException("Expected a filter-generated start on the loaded clock");
		}
		int first = Math.toIntExact(offset / SECOND);
		int size = Math.toIntExact(Math.ceilDiv(clip.endMicros() - start, SECOND));
		if (activity.samples.isEmpty()) {
			throw new IllegalArgumentException("Activity has no samples for clip");
		}
		List<Activity.Sample> samples = new ArrayList<>(size);
		Bin[] bins = new Bin[size];
		for (int i = 0; i < size; i++) {
			Activity.Sample sample = activity.samples.get(Math.min(first + i, activity.samples.size() - 1));
			samples.add(sample);
			bins[i] = new Bin();
			bins[i].path = sample.path;
		}
		addEvents(clip, events, bins);
		Evidence[] evidence = new Evidence[size];
		for (int i = 0; i < size; i++) evidence[i] = classifySecond(bins, samples, i, config);
		return summarize(clip, evidence, config);
	}

	private static int index(RecordingClip clip, long time) {
		return (int) ((time - clip.startMicros()) / SECOND);
	}

	private static void addEvents(RecordingClip clip, GameplayEvents events, Bin[] bins) {
		for (var times : List.of(events.attack, events.dealt, events.received)) {
			for (long t : times) if (clip.contains(t)) bins[index(clip, t)].combat++;
		}
		for (var p : events.placements) {
			if (clip.contains(p.use()) && clip.contains(p.update())) bins[index(clip, p.use())].placements++;
		}
		for (long t : events.digging) if (clip.contains(t)) bins[index(clip, t)].digging++;
	}

	private static Evidence classifySecond(Bin[] bins, List<Activity.Sample> samples, int i, LabelConfig config) {
		int radius = config.windowRadiusSeconds;
		int start = Math.max(0, i - radius), end = Math.min(i + radius + 1, bins.length);
		int fights = 0, placements = 0, digging = 0, moving = 0;
		int nearestFight = Integer.MAX_VALUE, nearestPlacement = Integer.MAX_VALUE;
		double path = 0;
		for (int j = start; j < end; j++) {
			Bin bin = bins[j];
			if (bin.combat > 0) {
				fights++;
				nearestFight = Math.min(nearestFight, Math.abs(i - j));
			}
			if (bin.placements > 0) {
				placements += bin.placements;
				nearestPlacement = Math.min(nearestPlacement, Math.abs(i - j));
			}
			if (bin.digging > 0) digging++;
			if (bin.path >= config.movementStepBlocks) moving++;
			path += bin.path;
		}
		if (nearestFight <= 2 || fights >= 2) return Evidence.fight;
		if (nearestPlacement <= 1 || placements >= 2) return Evidence.placement;
		var from = samples.get(start);
		var to = samples.get(end - 1);
		double net = from.positioned && to.positioned ? from.distance(to) : 0;
		if (digging >= 2 && net < config.digMaxNetBlocks) return Evidence.blockWork;
		if (moving >= 2 && (net >= config.travelNetBlocks || path >= config.travelPathBlocks)) return Evidence.movement;
		return path >= config.slightMotionBlocks ? Evidence.slightMotion : Evidence.noSignal;
	}

	private static Label clipPrior(Evidence[] evidence) {
		var votes = new EnumMap<Label, Integer>(Label.class);
		for (Evidence kind : evidence) {
			if (kind.supported) votes.merge(kind.label, 1, Integer::sum);
		}
		if (votes.isEmpty()) {
			for (Evidence kind : evidence) {
				if (kind != Evidence.noSignal) votes.merge(kind.label, 1, Integer::sum);
			}
		}
		Label winner = null;
		int best = 0;
		for (var entry : votes.entrySet()) {
			if (entry.getValue() > best) {
				winner = entry.getKey();
				best = entry.getValue();
			}
		}
		return winner;
	}

	private static Row summarize(RecordingClip clip, Evidence[] evidence, LabelConfig config) {
		List<Span> spans = new ArrayList<>();
		var durations = new EnumMap<Label, Long>(Label.class);
		Label prior = config.enableClipPriorFallback ? clipPrior(evidence) : null;
		long supported = 0;
		for (int i = 0; i < evidence.length; i++) {
			Evidence kind = evidence[i];
			Label label = kind.label;
			if (!kind.supported) {
				Label nearby = config.enableContextFallback ? nearby(evidence, i, config.contextRadiusSeconds) : null;
				if (nearby != null) {
					kind = Evidence.context;
					label = nearby;
				} else if (kind == Evidence.noSignal && prior != null) {
					kind = Evidence.clipPrior;
					label = prior;
				}
			}
			long start = clip.startMicros() + i * SECOND;
			long end = Math.min(clip.endMicros(), start + SECOND);
			durations.merge(label, end - start, Long::sum);
			if (kind.supported) supported += end - start;
			if (!spans.isEmpty() && spans.getLast().label == label && spans.getLast().evidence == kind) {
				start = spans.removeLast().startMicros;
			}
			spans.add(new Span(start, end, label, kind, kind.supported));
		}
		Label dominant = Label.traveling;
		for (Label label : Label.values()) {
			if (durations.getOrDefault(label, 0L) > durations.getOrDefault(dominant, 0L)) dominant = label;
		}
		return new Row(clip, dominant, supported, spans);
	}

	private static Label nearby(Evidence[] evidence, int i, int radius) {
		for (int d = 1; d <= radius; d++) {
			if (i >= d && evidence[i - d].supported) return evidence[i - d].label;
			if (i + d < evidence.length && evidence[i + d].supported) return evidence[i + d].label;
		}
		return null;
	}
}
