package mod.kelvinlby.opencrafter.encoder.client;

import net.minecraft.client.player.LocalPlayer;
import net.minecraft.util.Mth;

/**
 * Unwraps recorded camera yaw/pitch across modulo wraps, snaps on initial join or server teleport,
 * and interpolates smoothly per rendered frame along the shortest angular path.
 */
final class RotationTracker {
	private static final float RECENTER_YAW_DEG = 3600.0F;

	private float yRot;
	private float xRot;
	private float appliedYRot;
	private float appliedXRot;
	private float previousYRot;
	private float previousXRot;
	private boolean rotationKnown;
	private boolean snapRotationNextTick;

	void accept(float rawY, float rawX) {
		if (Float.isFinite(rawY)) {
			if (!rotationKnown) {
				yRot = Mth.wrapDegrees(rawY);
				appliedYRot = yRot;
				previousYRot = yRot;
				snapRotationNextTick = true;
			} else {
				yRot = shortestTarget(yRot, rawY);
			}
		}
		if (Float.isFinite(rawX)) {
			float clampedX = Mth.clamp(rawX, -90.0F, 90.0F);
			xRot = clampedX;
			if (!rotationKnown) {
				appliedXRot = clampedX;
				previousXRot = clampedX;
			}
		}
		if (Float.isFinite(rawY) || Float.isFinite(rawX)) {
			rotationKnown = true;
		}
	}

	float currentYRot() {
		return yRot;
	}

	float currentXRot() {
		return xRot;
	}

	void beforeTick(LocalPlayer player) {
		if (!rotationKnown) {
			return;
		}
		if (snapRotationNextTick) {
			snapRotationNextTick = false;
			yRot = Mth.wrapDegrees(yRot);
			previousYRot = yRot;
			appliedYRot = yRot;
			previousXRot = xRot;
			appliedXRot = xRot;
			snapPlayerRotation(player, appliedYRot, appliedXRot);
		} else {
			previousYRot = appliedYRot;
			previousXRot = appliedXRot;
			appliedYRot = shortestTarget(previousYRot, yRot);
			yRot = appliedYRot;
			appliedXRot = xRot;
			recenterIfLarge(player);
			player.yRotO = previousYRot;
			player.xRotO = previousXRot;
			player.setYRot(appliedYRot);
			player.setXRot(appliedXRot);
			alignBobToYaw(player, appliedYRot);
		}
	}

	/** Every frame before rendering: the camera turns smoothly along the shortest angular path. */
	void beforeFrame(LocalPlayer player, float partialTick) {
		if (!rotationKnown) {
			return;
		}
		float frameYRot = interpolateYaw(previousYRot, appliedYRot, partialTick);
		float frameXRot = Mth.lerp(partialTick, previousXRot, appliedXRot);
		// Set both yRotO and yRot so Entity.getViewYRot(partialTick) uses frameYRot directly
		// instead of double-interpolating against Entity.baseTick()'s yRotO.
		player.yRotO = frameYRot;
		player.xRotO = frameXRot;
		player.setYRot(frameYRot);
		player.setXRot(frameXRot);
	}

	void onServerTeleport(boolean snapTeleports) {
		if (snapTeleports) {
			rotationKnown = false;
			snapRotationNextTick = true;
		}
	}

	void reset() {
		rotationKnown = false;
		snapRotationNextTick = false;
	}

	/** Signed shortest angular step from {@code from} to {@code to} in {@code [-180, 180)} degrees. */
	static float shortestDelta(float from, float to) {
		return Mth.wrapDegrees(Mth.wrapDegrees(to) - Mth.wrapDegrees(from));
	}

	/** Returns the angle equivalent to {@code rawTarget} (mod 360) closest to {@code current}. */
	static float shortestTarget(float current, float rawTarget) {
		if (!Float.isFinite(rawTarget)) {
			return current;
		}
		return current + shortestDelta(current, rawTarget);
	}

	/** Shortest-path linear interpolation from {@code from} to {@code to} at {@code partialTick}. */
	static float interpolateYaw(float from, float to, float partialTick) {
		return from + partialTick * shortestDelta(from, to);
	}

	private static void snapPlayerRotation(LocalPlayer player, float yaw, float pitch) {
		player.setYRot(yaw);
		player.yRotO = yaw;
		player.setXRot(pitch);
		player.xRotO = pitch;
		player.yBob = yaw;
		player.yBobO = yaw;
		player.xBob = pitch;
		player.xBobO = pitch;
		player.yHeadRot = yaw;
		player.yHeadRotO = yaw;
		player.yBodyRot = yaw;
		player.yBodyRotO = yaw;
	}

	/** Keeps hand-sway yBob within +-180 deg of yaw so modulo shifts never spin the held item. */
	private static void alignBobToYaw(LocalPlayer player, float yaw) {
		float shift = (yaw - player.yBob) - shortestDelta(player.yBob, yaw);
		if (Math.abs(shift) > 1.0F) {
			player.yBob += shift;
			player.yBobO += shift;
		}
	}

	/** Subtracts an exact multiple of 360 deg once yaw grows large, keeping float32 precision with zero jump. */
	private void recenterIfLarge(LocalPlayer player) {
		if (Math.abs(appliedYRot) <= RECENTER_YAW_DEG) {
			return;
		}
		float shift = Math.round(appliedYRot / 360.0F) * 360.0F;
		yRot -= shift;
		appliedYRot -= shift;
		previousYRot -= shift;
		player.setYRot(player.getYRot() - shift);
		player.yRotO -= shift;
		player.yBob -= shift;
		player.yBobO -= shift;
		player.yHeadRot -= shift;
		player.yHeadRotO -= shift;
		player.yBodyRot -= shift;
		player.yBodyRotO -= shift;
	}
}
