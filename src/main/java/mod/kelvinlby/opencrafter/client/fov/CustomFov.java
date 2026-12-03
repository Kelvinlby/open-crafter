package mod.kelvinlby.opencrafter.client.fov;

import mod.kelvinlby.opencrafter.core.config.ConfigStore;
import mod.kelvinlby.opencrafter.core.config.CustomFovConfig;

/** The field of view drawn: a fixed one when configured, otherwise the game's own. */
final class CustomFov {
	private final ConfigStore config;

	CustomFov(ConfigStore config) {
		this.config = config;
	}

	/** Field of view of the world, given the game's. */
	float world(float vanilla) {
		CustomFovConfig settings = config.get().customFov;
		return settings.enabled ? settings.fov : vanilla;
	}

	/** Field of view of hands, held items and the fire overlay, given the game's. */
	float hand(float vanilla) {
		CustomFovConfig settings = config.get().customFov;
		return settings.enabled && !settings.handFix ? settings.fov : vanilla;
	}
}
