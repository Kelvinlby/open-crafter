package mod.kelvinlby.opencrafter.client.config;

import dev.isxander.yacl3.api.Option;
import dev.isxander.yacl3.api.OptionGroup;
import mod.kelvinlby.opencrafter.core.config.InventoryViewConfig;

import java.util.List;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** Inventory screen animations and tooltips. */
final class InventoryViewSection {
	private static final InventoryViewConfig DEFAULTS = new InventoryViewConfig();

	private InventoryViewSection() {
	}

	static List<OptionGroup> groups(InventoryViewConfig draft) {
		return List.of(inventoryView(draft));
	}

	private static OptionGroup inventoryView(InventoryViewConfig draft) {
		return Tabs.group("inventory_view")
			.option(Options.bool("inventory_view.hide_tooltips", DEFAULTS.hideTooltips, () -> draft.hideTooltips, value -> draft.hideTooltips = value))
			.option(Options.bool("inventory_view.backpack.open", DEFAULTS.backpackOpen, () -> draft.backpackOpen, value -> draft.backpackOpen = value))
			.option(flightTicks("inventory_view.backpack.fly_in_ticks", DEFAULTS.backpackFlyInTicks,
				() -> draft.backpackFlyInTicks, value -> draft.backpackFlyInTicks = value))
			.option(flightTicks("inventory_view.backpack.fly_out_ticks", DEFAULTS.backpackFlyOutTicks,
				() -> draft.backpackFlyOutTicks, value -> draft.backpackFlyOutTicks = value))
			.build();
	}

	private static Option<Integer> flightTicks(String path, int fallback, Supplier<Integer> getter, Consumer<Integer> setter) {
		return Options.intSlider(path, fallback, InventoryViewConfig.MIN_FLIGHT_TICKS, InventoryViewConfig.MAX_FLIGHT_TICKS, getter, setter);
	}
}
