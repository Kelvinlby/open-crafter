package mod.kelvinlby.opencrafter.client.fov;

import org.jspecify.annotations.Nullable;

/** Static entry points for the custom FOV mixins; vanilla's field of view until {@link CustomFovModule} is installed. */
public final class CustomFovHooks {
	private static @Nullable CustomFov fov;

	private CustomFovHooks() {
	}

	static void install(CustomFov customFov) {
		fov = customFov;
	}

	public static float worldFov(float vanilla) {
		return fov == null ? vanilla : fov.world(vanilla);
	}

	public static float handFov(float vanilla) {
		return fov == null ? vanilla : fov.hand(vanilla);
	}
}
