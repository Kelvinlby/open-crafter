package mod.kelvinlby.opencrafter.client.config;

import dev.isxander.yacl3.api.ConfigCategory;
import mod.kelvinlby.opencrafter.core.config.OpenCrafterConfig;

import java.util.List;
import java.util.stream.Stream;

/** Purely visual animations: contact effects in the world and the inventory screens. */
final class EffectsTab {
	private EffectsTab() {
	}

	static ConfigCategory build(OpenCrafterConfig draft) {
		return Tabs.of("effects", Stream.of(
			ContactEffectsSection.groups(draft.contactEffects),
			InventoryViewSection.groups(draft.inventoryView)
		).flatMap(List::stream).toList());
	}
}
