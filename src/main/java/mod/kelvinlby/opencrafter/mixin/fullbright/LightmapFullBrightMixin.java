package mod.kelvinlby.opencrafter.mixin.fullbright;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.textures.GpuTexture;
import mod.kelvinlby.opencrafter.client.fullbright.FullBrightHooks;
import net.minecraft.client.renderer.Lightmap;
import net.minecraft.client.renderer.state.LightmapRenderState;
import org.joml.Vector4f;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Full bright (Gamma): the lightmap is cleared to white instead of computed, through the backend-neutral command
 * encoder. Another mod doing the same first cancels this one with the same result.
 */
@Mixin(Lightmap.class)
abstract class LightmapFullBrightMixin {
	private static final Vector4f WHITE = new Vector4f(1, 1, 1, 1);

	@Shadow
	@Final
	private GpuTexture texture;

	@Inject(method = "render", at = @At("HEAD"), cancellable = true)
	private void openCrafter$whiteLightmap(LightmapRenderState state, CallbackInfo ci) {
		if (FullBrightHooks.whiteLightmap()) {
			RenderSystem.getDevice().createCommandEncoder().clearColorTexture(texture, WHITE);
			ci.cancel();
		}
	}
}
