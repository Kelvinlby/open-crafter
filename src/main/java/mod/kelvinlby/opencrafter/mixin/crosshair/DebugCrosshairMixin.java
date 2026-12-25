package mod.kelvinlby.opencrafter.mixin.crosshair;

import mod.kelvinlby.opencrafter.client.crosshair.CrosshairHooks;
import net.minecraft.client.renderer.DebugCrosshairRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Hidden crosshair: skips the debug screen's 3D crosshair too, which replaces the HUD's when enabled. */
@Mixin(DebugCrosshairRenderer.class)
abstract class DebugCrosshairMixin {
	@Inject(method = "render", at = @At("HEAD"), cancellable = true)
	private void openCrafter$hideCrosshair(CallbackInfo ci) {
		if (CrosshairHooks.hidden()) {
			ci.cancel();
		}
	}
}
