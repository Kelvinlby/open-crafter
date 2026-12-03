package mod.kelvinlby.opencrafter.mixin.handview;

import mod.kelvinlby.opencrafter.client.handview.HandViewHooks;
import net.minecraft.client.renderer.GameRenderer;
import org.joml.Matrix4fc;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

/** Hand view: the world's view bobbing (hurt tilt and walking bob), as vanilla multiplies it into the level's projection. */
@Mixin(GameRenderer.class)
abstract class GameRendererBobMixin {
	@ModifyArg(method = "renderLevel", at = @At(value = "INVOKE", target = "Lorg/joml/Matrix4f;mul(Lorg/joml/Matrix4fc;)Lorg/joml/Matrix4f;", ordinal = 0))
	private Matrix4fc openCrafter$noteWorldBob(Matrix4fc bob) {
		HandViewHooks.noteWorldBob(bob);
		return bob;
	}
}
