package mod.kelvinlby.opencrafter.client.fullbright;

import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import org.jspecify.annotations.Nullable;

/**
 * A client-side Night Vision effect kept on the player (Full Bright's Potion). Only the effect added here is ever
 * renewed or taken off: a Night Vision effect from the server, or added by another mod, is left alone.
 */
final class NightVision {
	/** Above 200 ticks, so vanilla's fading out near the end never shows. */
	private static final int TICKS = 420;

	private @Nullable MobEffectInstance own;

	/** Keeps the effect on {@code player} for another while. */
	void keep(LocalPlayer player) {
		MobEffectInstance current = player.getEffect(MobEffects.NIGHT_VISION);
		if (current == null) {
			own = effect();
			player.addEffect(own);
		} else if (current == own && current.getDuration() < TICKS) {
			current.update(effect());
		}
	}

	/** Takes the effect added here off {@code player}, if it is still the one on. */
	void release(@Nullable LocalPlayer player) {
		if (player != null && own != null && player.getEffect(MobEffects.NIGHT_VISION) == own) {
			player.removeEffect(MobEffects.NIGHT_VISION);
		}
		own = null;
	}

	/** Whether {@code effect} is the one added here. */
	boolean isOwn(MobEffectInstance effect) {
		return effect == own;
	}

	private static MobEffectInstance effect() {
		return new MobEffectInstance(MobEffects.NIGHT_VISION, TICKS, 0);
	}
}
