package mod.kelvinlby.opencrafter.mixin.worldblock;

import mod.kelvinlby.opencrafter.client.worldblock.SectionRemesh;
import net.minecraft.client.renderer.LevelRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Temporary block models: a section mesh went live. Vanilla's section dispatcher and Sodium both
 * report it here (for vanilla's transient blocks), with the time its compile started.
 */
@Mixin(LevelRenderer.class)
abstract class LevelRendererRemeshMixin {
	@Inject(method = "removeTransientBlocksInSection", at = @At("HEAD"))
	private void openCrafter$onSectionMeshLive(long sectionNode, long compileTaskStartTimeNs, CallbackInfo ci) {
		SectionRemesh.onMeshLive(sectionNode, compileTaskStartTimeNs);
	}
}
