package mod.kelvinlby.opencrafter.client.handview.anim;

import mod.kelvinlby.opencrafter.core.math.Easing;

/**
 * How far toward the eye a flight leaving the hand is drawn. Shrinking it about the eye keeps it
 * exactly where it is on screen and only brings it nearer, so it leaves the hand in front of
 * everything, as the hand is drawn, even when the hand's place in the world is inside a block. Once
 * it is released (the eye can see where it really is), it eases out to its true distance over a
 * short stretch of its way and is hidden by nearer blocks from then on.
 */
public final class LaunchDepth {
	/**
	 * A flight leaves the hand drawn this far from the eye (blocks): nearer than any block can be,
	 * since the player's hitbox keeps them at least 0.3 away, and past the near plane (0.05).
	 */
	public static final float HAND_DISTANCE = 0.15F;
	/** Share of the way over which it eases out to its true distance once released. */
	public static final float EASE_OUT = 0.25F;

	private LaunchDepth() {
	}

	/**
	 * The factor to shrink a flight about the eye by, {@code weight} of the way along, when its
	 * centre is {@code distance} blocks from the eye; {@code releasedAt}: how far along it was
	 * released, NaN while it is not. Below 1 until it eased out.
	 */
	public static float scale(float weight, float releasedAt, float distance) {
		float atHand = distance <= HAND_DISTANCE ? 1 : HAND_DISTANCE / distance;
		if (Float.isNaN(releasedAt)) {
			return atHand;
		}
		float released = (float) Easing.smooth((weight - releasedAt) / EASE_OUT);
		return atHand + (1 - atHand) * released;
	}
}
