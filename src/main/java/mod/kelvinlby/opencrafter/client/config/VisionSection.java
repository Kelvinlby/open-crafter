package mod.kelvinlby.opencrafter.client.config;

import dev.isxander.yacl3.api.OptionGroup;
import mod.kelvinlby.opencrafter.client.vision.VisionControl;
import mod.kelvinlby.opencrafter.client.vision.model.VisionSettings;
import mod.kelvinlby.opencrafter.core.config.VisionConfig;

/** How often frames are pushed to backends, and the vision sensor's status. */
final class VisionSection {
	private static final VisionConfig DEFAULTS = new VisionConfig();

	private VisionSection() {
	}

	static OptionGroup rate(VisionConfig draft) {
		return Tabs.group("vision.rate")
			.option(Options.choice("vision.rate_mode", VisionConfig.RateMode.class, DEFAULTS.rateMode, () -> draft.rateMode, value -> draft.rateMode = value))
			.option(Options.doubleField("vision.fixed_hz", DEFAULTS.fixedHz, VisionSettings.MIN_HZ, VisionSettings.MAX_HZ,
				() -> draft.fixedHz, value -> draft.fixedHz = value))
			.build();
	}

	static OptionGroup status(VisionControl control) {
		return StatusLabels.group("vision.status", control.status());
	}
}
