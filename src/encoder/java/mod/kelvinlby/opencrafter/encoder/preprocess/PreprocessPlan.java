package mod.kelvinlby.opencrafter.encoder.preprocess;

import mod.kelvinlby.opencrafter.encoder.config.EncodeConfig;
import mod.kelvinlby.opencrafter.encoder.format.Recording;

import java.io.IOException;

/**
 * Results of offline full-recording pre-passes computed once before the client loads the world.
 * Future full-recording analyses belong here alongside {@link SlotDwellPlan}.
 */
public final class PreprocessPlan {
	public static final PreprocessPlan PASSTHROUGH = new PreprocessPlan(SlotDwellPlan.PASSTHROUGH);

	private final SlotDwellPlan slotPlan;

	public PreprocessPlan(SlotDwellPlan slotPlan) {
		this.slotPlan = slotPlan;
	}

	/** Scans the recording once for any enabled offline pre-passes. */
	public static PreprocessPlan analyze(Recording recording, EncodeConfig.Preprocess config) throws IOException {
		if (!config.enabled) {
			return PASSTHROUGH;
		}
		SlotDwellPlan slots = config.slotPruningEnabled()
			? SlotPruner.analyze(recording, config.minWorldY, config.maxWorldY)
			: SlotDwellPlan.PASSTHROUGH;
		return new PreprocessPlan(slots);
	}

	public SlotDwellPlan slotPlan() {
		return slotPlan;
	}
}
