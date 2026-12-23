package mod.kelvinlby.opencrafter.encoder.mixin;

import net.minecraft.client.player.FirstPersonHandsAndItems;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Lets the encoder snap the visible main-hand item when making silent hotbar swaps explicit. */
@Mixin(FirstPersonHandsAndItems.class)
public interface FirstPersonHandsAndItemsAccessor {
	@Accessor("mainHandItem")
	void openCrafterEncoder$setMainHandItem(ItemStack stack);

	@Accessor("mainHandHeight")
	void openCrafterEncoder$setMainHandHeight(float height);

	@Accessor("oMainHandHeight")
	void openCrafterEncoder$setOMainHandHeight(float height);
}
