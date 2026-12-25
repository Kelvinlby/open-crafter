package mod.kelvinlby.opencrafter.client.crosshair;

import mod.kelvinlby.opencrafter.core.config.ConfigStore;
import org.jspecify.annotations.Nullable;

/** Static entry point for the crosshair mixins; the crosshair is drawn until {@link CrosshairModule} is installed. */
public final class CrosshairHooks {
	private static @Nullable ConfigStore config;

	private CrosshairHooks() {
	}

	static void install(ConfigStore store) {
		config = store;
	}

	public static boolean hidden() {
		return config != null && config.get().crosshair.hidden;
	}
}
