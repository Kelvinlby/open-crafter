package mod.kelvinlby.opencrafter.encoder.preprocess;

import mod.kelvinlby.opencrafter.encoder.format.Recording;
import mod.kelvinlby.opencrafter.encoder.pipeline.EncodeConfig;

import java.io.IOException;

/**
 * Results of offline full-recording pre-passes computed once before the client loads the world.
 * Future full-recording analyses belong here alongside {@link SlotPruner.Plan}.
 */
public final class PreprocessPlan {
	public static final PreprocessPlan PASSTHROUGH = new PreprocessPlan(SlotPruner.Plan.PASSTHROUGH);

	private final SlotPruner.Plan slotPlan;

	public PreprocessPlan(SlotPruner.Plan slotPlan) {
		this.slotPlan = slotPlan;
	}

	/** Scans the recording once for any enabled offline pre-passes. */
	public static PreprocessPlan analyze(Recording recording, EncodeConfig.Preprocess config) throws IOException {
		if (!config.enabled) {
			return PASSTHROUGH;
		}
		SlotPruner.Plan slots = config.slotPruningEnabled()
			? SlotPruner.analyze(recording)
			: SlotPruner.Plan.PASSTHROUGH;
		return new PreprocessPlan(slots);
	}

	public SlotPruner.Plan slotPlan() {
		return slotPlan;
	}
}
