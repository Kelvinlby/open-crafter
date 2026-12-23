package mod.kelvinlby.opencrafter.encoder.preprocess;

import net.minecraft.world.phys.Vec3;

/** Live replay world context supplied to every online {@link PreprocessPass} on each tick. */
public record PreprocessContext(
	Vec3 eyePos,
	int minY,
	int maxY,
	boolean digging,
	ActionRaycast raycast,
	TickLookahead lookahead
) {
	public PreprocessContext withLookahead(TickLookahead nextLookahead) {
		return new PreprocessContext(eyePos, minY, maxY, digging, raycast, nextLookahead);
	}
}
