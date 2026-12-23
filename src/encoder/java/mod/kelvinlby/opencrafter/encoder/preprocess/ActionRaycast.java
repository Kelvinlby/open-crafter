package mod.kelvinlby.opencrafter.encoder.preprocess;

import net.minecraft.network.protocol.Packet;

/**
 * Verifies whether a candidate camera {@link Rotation} satisfies raycast (including block/entity
 * occlusion, exact target shape/face) and interaction reach for a single recorded action packet.
 */
@FunctionalInterface
public interface ActionRaycast {
	ActionRaycast ALWAYS_FALSE = (candidate, original, action, selectedSlot) -> false;

	/**
	 * Returns {@code true} only if performing {@code action} with {@code candidate} instead of
	 * {@code original} hits the exact intended target within valid reach distance.
	 *
	 * @param selectedSlot hotbar slot {@code 0..8} if switched earlier in the same tick/excursion,
	 *                     or {@code -1} to use the player's currently selected slot
	 */
	boolean satisfies(Rotation candidate, Rotation original, Packet<?> action, int selectedSlot);
}
