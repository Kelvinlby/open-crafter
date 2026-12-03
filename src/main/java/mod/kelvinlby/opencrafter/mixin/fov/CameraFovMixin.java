package mod.kelvinlby.opencrafter.mixin.fov;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import mod.kelvinlby.opencrafter.client.fov.CustomFovHooks;
import net.minecraft.client.Camera;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Custom FOV: replaces the camera's field of view. Applied before other mods' mixins (priority below the
 * default), so what they do to the result (another mod's zoom or its own fixed FOV) still comes on top.
 */
@Mixin(value = Camera.class, priority = 900)
abstract class CameraFovMixin {
	@ModifyReturnValue(method = "calculateFov", at = @At("RETURN"))
	private float openCrafter$worldFov(float vanilla) {
		return CustomFovHooks.worldFov(vanilla);
	}

	@ModifyReturnValue(method = "calculateHudFov", at = @At("RETURN"))
	private float openCrafter$handFov(float vanilla) {
		return CustomFovHooks.handFov(vanilla);
	}
}
