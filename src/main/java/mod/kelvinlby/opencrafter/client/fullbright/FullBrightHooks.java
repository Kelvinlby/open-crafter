package mod.kelvinlby.opencrafter.client.fullbright;

import net.minecraft.world.effect.MobEffectInstance;
import org.jspecify.annotations.Nullable;

/**
 * Static entry points for the full bright mixins; vanilla's light until {@link FullBrightModule} is installed.
 * The light levels are read on chunk-compile threads too.
 */
public final class FullBrightHooks {
	private static @Nullable FullBright fullBright;

	private FullBrightHooks() {
	}

	static void install(FullBright instance) {
		fullBright = instance;
	}

	/** Whether the lightmap is drawn all white instead of computed (Gamma). */
	public static boolean whiteLightmap() {
		return fullBright != null && fullBright.whiteLightmap();
	}

	/** Packed light coords of a block or entity, raised to the minimum light (Luminance). */
	public static int raiseLight(int packed) {
		return fullBright == null ? packed : fullBright.minimumLight().raise(packed);
	}

	/** A block light level (0-15) raised to the minimum block light. */
	public static int raiseBlockLight(int level) {
		return fullBright == null ? level : Math.max(level, fullBright.minimumLight().block());
	}

	/** A sky light level (0-15) raised to the minimum sky light. */
	public static int raiseSkyLight(int level) {
		return fullBright == null ? level : Math.max(level, fullBright.minimumLight().sky());
	}

	/** Whether {@code effect} is Full Bright's client-side Night Vision, which is not part of the player's status. */
	public static boolean isOwnEffect(MobEffectInstance effect) {
		return fullBright != null && fullBright.isOwnEffect(effect);
	}
}
