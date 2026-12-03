package mod.kelvinlby.opencrafter.client.fullbright;

import mod.kelvinlby.opencrafter.client.compat.ShaderModCompat;
import mod.kelvinlby.opencrafter.core.config.ConfigStore;
import mod.kelvinlby.opencrafter.core.config.FullBrightConfig;
import mod.kelvinlby.opencrafter.core.config.FullBrightConfig.BrightnessMode;
import mod.kelvinlby.opencrafter.core.config.FullBrightConfig.LightType;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.effect.MobEffectInstance;
import org.jspecify.annotations.Nullable;

/**
 * Applies the current dimension's full bright mode once a tick; only that mode's effect is on. Shader packs light the
 * world themselves and ignore the lightmap, so while one is in use Gamma raises block light to full instead.
 */
final class FullBright {
	private final ConfigStore config;
	private final NightVision nightVision = new NightVision();
	private final MinimumLight minimumLight = new MinimumLight();
	private volatile boolean whiteLightmap;

	FullBright(ConfigStore config) {
		this.config = config;
	}

	void tick(Minecraft minecraft) {
		FullBrightConfig settings = config.get().fullBright;
		ClientLevel level = minecraft.level;
		BrightnessMode mode = level == null ? null : DimensionMode.of(settings, level.dimension());
		whiteLightmap = mode == BrightnessMode.GAMMA;
		applyPotion(mode == BrightnessMode.POTION, minecraft.player);
		applyMinimumLight(mode, settings);
	}

	/** Whether every light level is drawn as full light. */
	boolean whiteLightmap() {
		return whiteLightmap;
	}

	MinimumLight minimumLight() {
		return minimumLight;
	}

	/** Whether {@code effect} is the client-side Night Vision added here (not the server's). */
	boolean isOwnEffect(MobEffectInstance effect) {
		return nightVision.isOwn(effect);
	}

	private void applyPotion(boolean on, @Nullable LocalPlayer player) {
		if (on && player != null) {
			nightVision.keep(player);
		} else {
			nightVision.release(player);
		}
	}

	private void applyMinimumLight(@Nullable BrightnessMode mode, FullBrightConfig settings) {
		if (mode == BrightnessMode.LUMINANCE && settings.lightType != null) {
			minimumLight.set(settings.lightType, Mth.clamp(settings.minimumLightLevel, FullBrightConfig.MIN_LIGHT_LEVEL, FullBrightConfig.MAX_LIGHT_LEVEL));
		} else if (mode == BrightnessMode.GAMMA && ShaderModCompat.isShaderPackInUse()) {
			minimumLight.set(LightType.BLOCK, FullBrightConfig.MAX_LIGHT_LEVEL);
		} else {
			minimumLight.clear();
		}
	}
}
