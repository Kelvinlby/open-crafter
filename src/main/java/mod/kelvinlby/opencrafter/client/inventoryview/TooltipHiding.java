package mod.kelvinlby.opencrafter.client.inventoryview;

import mod.kelvinlby.opencrafter.core.config.ConfigStore;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;

/** Inventory screens drawn without any tooltip, when configured. */
final class TooltipHiding {
	private final ConfigStore config;

	TooltipHiding(ConfigStore config) {
		this.config = config;
	}

	/** Whether {@code screen} draws no tooltip. */
	boolean hides(Screen screen) {
		return screen instanceof AbstractContainerScreen<?> && config.get().inventoryView.hideTooltips;
	}
}
