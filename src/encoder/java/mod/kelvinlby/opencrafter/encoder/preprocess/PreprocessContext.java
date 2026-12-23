package mod.kelvinlby.opencrafter.encoder.preprocess;

import net.minecraft.world.phys.Vec3;

/** Live replay world context supplied to every online {@link PreprocessPass} on each tick. */
public record PreprocessContext(
	Vec3 playerPos,
	Vec3 eyePos,
	int minY,
	int maxY,
	boolean digging,
	boolean passenger,
	boolean sneaking,
	boolean movingKeys,
	ActionRaycast raycast,
	TickLookahead lookahead
) {
	public PreprocessContext withLookahead(TickLookahead nextLookahead) {
		return new PreprocessContext(playerPos, eyePos, minY, maxY, digging, passenger, sneaking, movingKeys, raycast, nextLookahead);
	}
}
