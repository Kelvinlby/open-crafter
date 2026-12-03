package mod.kelvinlby.opencrafter.mixin.inventoryview;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import mod.kelvinlby.opencrafter.client.inventoryview.InventoryViewHooks;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** Inventory view: drops the deferred tooltip of an inventory screen that hides tooltips; it is still cleared. */
@Mixin(GuiGraphicsExtractor.class)
abstract class GuiGraphicsTooltipMixin {
	@WrapOperation(method = "extractDeferredElements", at = @At(value = "INVOKE", target = "Ljava/lang/Runnable;run()V"))
	private void openCrafter$drawTooltip(Runnable tooltip, Operation<Void> original) {
		if (!InventoryViewHooks.hidesTooltip()) {
			original.call(tooltip);
		}
	}
}
