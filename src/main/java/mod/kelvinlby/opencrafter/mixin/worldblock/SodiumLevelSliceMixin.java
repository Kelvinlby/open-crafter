package mod.kelvinlby.opencrafter.mixin.worldblock;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.llamalad7.mixinextras.sugar.Local;
import mod.kelvinlby.opencrafter.client.worldblock.WorldBlockHooks;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

/**
 * World blocks: what Sodium's chunk mesher draws at a block temporarily replaced by an animated
 * model. Skipped when Sodium is not installed (or has changed).
 */
@Pseudo
@Mixin(targets = "net.caffeinemc.mods.sodium.client.world.LevelSlice")
abstract class SodiumLevelSliceMixin {
	@ModifyReturnValue(method = "getBlockState(III)Lnet/minecraft/world/level/block/state/BlockState;", at = @At("RETURN"), require = 0)
	private BlockState openCrafter$meshedState(BlockState state, @Local(argsOnly = true, ordinal = 0) int x, @Local(argsOnly = true, ordinal = 1) int y,
		@Local(argsOnly = true, ordinal = 2) int z) {
		return WorldBlockHooks.meshedState(x, y, z, state);
	}
}
