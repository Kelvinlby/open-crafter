package mod.kelvinlby.opencrafter.mixin.fullbright;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import mod.kelvinlby.opencrafter.client.fullbright.FullBrightHooks;
import net.minecraft.client.renderer.entity.EntityRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** Full bright (Luminance): entities' light, raised to the minimum. */
@Mixin(EntityRenderer.class)
abstract class EntityRendererFullBrightMixin {
	@ModifyReturnValue(method = "getPackedLightCoords", at = @At("RETURN"))
	private int openCrafter$minimumLight(int packed) {
		return FullBrightHooks.raiseLight(packed);
	}
}
