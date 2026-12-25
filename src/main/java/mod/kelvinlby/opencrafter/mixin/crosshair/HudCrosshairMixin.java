package mod.kelvinlby.opencrafter.mixin.crosshair;

import mod.kelvinlby.opencrafter.client.crosshair.CrosshairHooks;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.Hud;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Hidden crosshair: the HUD never submits the crosshair or its attack indicator, so they are neither
 * drawn nor part of the HUD coverage mask flow is made from.
 */
@Mixin(Hud.class)
abstract class HudCrosshairMixin {
	@Inject(method = "extractCrosshair", at = @At("HEAD"), cancellable = true)
	private void openCrafter$hideCrosshair(GuiGraphicsExtractor graphics, DeltaTracker deltaTracker, CallbackInfo ci) {
		if (CrosshairHooks.hidden()) {
			ci.cancel();
		}
	}
}
