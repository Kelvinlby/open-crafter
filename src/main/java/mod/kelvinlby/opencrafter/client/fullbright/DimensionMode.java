package mod.kelvinlby.opencrafter.client.fullbright;

import mod.kelvinlby.opencrafter.core.config.FullBrightConfig;
import mod.kelvinlby.opencrafter.core.config.FullBrightConfig.BrightnessMode;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import org.jspecify.annotations.Nullable;

/** The full bright mode of a dimension, as configured. */
final class DimensionMode {
	private DimensionMode() {
	}

	/** The mode in {@code dimension}, or null while full bright is off. */
	static @Nullable BrightnessMode of(FullBrightConfig settings, ResourceKey<Level> dimension) {
		if (!settings.enabled) {
			return null;
		}
		BrightnessMode mode = configured(settings, dimension);
		return mode == null ? BrightnessMode.GAMMA : mode;
	}

	private static @Nullable BrightnessMode configured(FullBrightConfig settings, ResourceKey<Level> dimension) {
		if (dimension == Level.NETHER) {
			return settings.netherMode;
		}
		if (dimension == Level.END) {
			return settings.endMode;
		}
		return settings.overworldMode;
	}
}
