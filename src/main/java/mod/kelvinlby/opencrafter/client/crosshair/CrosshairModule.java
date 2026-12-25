package mod.kelvinlby.opencrafter.client.crosshair;

import mod.kelvinlby.opencrafter.api.ModContext;
import mod.kelvinlby.opencrafter.api.ModModule;

/** Hides the crosshair; purely visual, configured from the settings screen. */
public final class CrosshairModule implements ModModule {
	@Override
	public void install(ModContext context) {
		CrosshairHooks.install(context.config());
	}
}
