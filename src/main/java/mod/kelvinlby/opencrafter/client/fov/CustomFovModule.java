package mod.kelvinlby.opencrafter.client.fov;

import mod.kelvinlby.opencrafter.api.ModContext;
import mod.kelvinlby.opencrafter.api.ModModule;

/** A fixed field of view; purely visual, configured from the settings screen. */
public final class CustomFovModule implements ModModule {
	@Override
	public void install(ModContext context) {
		CustomFovHooks.install(new CustomFov(context.config()));
	}
}
