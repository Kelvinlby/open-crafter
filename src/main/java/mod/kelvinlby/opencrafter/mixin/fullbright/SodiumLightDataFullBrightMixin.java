package mod.kelvinlby.opencrafter.mixin.fullbright;

import mod.kelvinlby.opencrafter.client.fullbright.FullBrightHooks;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/**
 * Full bright (Luminance): Sodium's block and sky light for meshing, raised to the minimum as vanilla's. Skipped when
 * Sodium is not installed (or has changed).
 */
@Pseudo
@Mixin(targets = "net.caffeinemc.mods.sodium.client.model.light.data.LightDataAccess", remap = false)
abstract class SodiumLightDataFullBrightMixin {
	@ModifyVariable(method = "compute", at = @At("STORE"), name = "sl", require = 0)
	private int openCrafter$minimumSky(int sl) {
		return FullBrightHooks.raiseSkyLight(sl);
	}

	@ModifyVariable(method = "compute", at = @At("STORE"), name = "bl", require = 0)
	private int openCrafter$minimumBlock(int bl) {
		return FullBrightHooks.raiseBlockLight(bl);
	}
}
