package mod.kelvinlby.opencrafter.client.config;

import dev.isxander.yacl3.api.OptionGroup;
import mod.kelvinlby.opencrafter.core.config.InputConfig;

/** Limits on keys held by backends. */
final class InputSection {
	private static final InputConfig DEFAULTS = new InputConfig();

	private InputSection() {
	}

	static OptionGroup holds(InputConfig draft) {
		return Tabs.group("input.holds")
			.option(Options.intField("input.hold_lease_ms", DEFAULTS.holdLeaseMillis, 0, 60_000,
				() -> draft.holdLeaseMillis, value -> draft.holdLeaseMillis = value))
			.option(Options.intField("input.max_hold_ms", DEFAULTS.maxHoldMillis, 0, 3_600_000,
				() -> draft.maxHoldMillis, value -> draft.maxHoldMillis = value))
			.build();
	}
}
