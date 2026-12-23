package mod.kelvinlby.opencrafter.encoder.preprocess;

import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;

/** Immutable camera orientation in degrees (Minecraft yaw/pitch convention). */
public record Rotation(float yaw, float pitch) {
	/** Signed shortest yaw difference from {@code this} to {@code target}, in degrees. */
	public double deltaYawTo(Rotation target) {
		return Mth.wrapDegrees(target.yaw - yaw);
	}

	/** Signed pitch difference from {@code this} to {@code target}, in degrees. */
	public double deltaPitchTo(Rotation target) {
		return target.pitch - pitch;
	}

	/** Euclidean angular distance in (wrapped yaw, pitch) space, in degrees. */
	public double angularDistance(Rotation other) {
		return Math.hypot(deltaYawTo(other), deltaPitchTo(other));
	}

	public boolean approxEquals(Rotation other, double epsDeg) {
		return isFinite() && other.isFinite() && angularDistance(other) <= epsDeg;
	}

	public boolean isFinite() {
		return Float.isFinite(yaw) && Float.isFinite(pitch);
	}

	/** Unit view direction vector matching {@link Entity#calculateViewVector(float, float)}. */
	public Vec3 viewVector() {
		return Entity.calculateViewVector(pitch, yaw);
	}
}
