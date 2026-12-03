package mod.kelvinlby.opencrafter.client.fullbright;

import mod.kelvinlby.opencrafter.api.ModContext;
import mod.kelvinlby.opencrafter.api.ModModule;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;

/** Makes the world fully bright, per dimension; purely visual, configured from the settings screen. */
public final class FullBrightModule implements ModModule {
	@Override
	public void install(ModContext context) {
		FullBright fullBright = new FullBright(context.config());
		FullBrightHooks.install(fullBright);
		ClientTickEvents.END_CLIENT_TICK.register(fullBright::tick);
	}
}
