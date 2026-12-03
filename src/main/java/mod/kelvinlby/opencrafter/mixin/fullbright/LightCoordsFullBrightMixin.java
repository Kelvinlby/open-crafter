package mod.kelvinlby.opencrafter.mixin.fullbright;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import mod.kelvinlby.opencrafter.client.fullbright.FullBrightHooks;
import net.minecraft.util.LightCoordsUtil;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** Full bright (Luminance): block light as vanilla's mesher bakes it into chunks, raised to the minimum. */
@Mixin(LightCoordsUtil.class)
abstract class LightCoordsFullBrightMixin {
	@ModifyReturnValue(method = "getLightCoords(Lnet/minecraft/util/LightCoordsUtil$BrightnessGetter;Lnet/minecraft/world/level/BlockAndLightGetter;"
		+ "Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/core/BlockPos;)I", at = @At("RETURN"))
	private static int openCrafter$minimumLight(int packed) {
		return FullBrightHooks.raiseLight(packed);
	}
}
