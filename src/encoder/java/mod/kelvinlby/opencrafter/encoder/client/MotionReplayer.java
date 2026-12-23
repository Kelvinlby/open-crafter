package mod.kelvinlby.opencrafter.encoder.client;

import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerboundMoveVehiclePacket;
import net.minecraft.network.protocol.game.ServerboundPlayerAbilitiesPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerCommandPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerInputPacket;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * Moves the local player along the recorded path. The player's own tick still runs (pose, sneaking,
 * sprinting, swimming, item-use slowdown, walk distance and bobbing all come from vanilla code fed
 * the recorded keys), but its movement is steered so that each tick ends exactly where the
 * recorded client said it was. The camera's rotation is interpolated per frame between the
 * rotations the recorded client sent at its tick ends.
 * <p>
 * While riding, the player sits where its vehicle puts it. A vehicle the client drives (boat,
 * horse) is steered onto the recorded vehicle path the same way; any other vehicle is moved by the
 * server's packets.
 */
final class MotionReplayer {
	/** Single-tick displacement above this (blocks^2) is a teleport/setback: snap instead of colliding across the world. */
	private static final double TELEPORT_DIST_SQ = 25.0;
	private static final float RECENTER_YAW_DEG = 3600.0F;

	private final boolean snapTeleports;
	private final ReplayInput input = new ReplayInput();
	private final List<Packet<?>> pendingPackets = new ArrayList<>();
	private @Nullable Vec3 target;
	private boolean targetThisTick;
	private boolean serverTeleported;
	private long teleportsSnapped;
	private @Nullable ServerboundMoveVehiclePacket vehicleMove;
	private boolean steerVehicleNextMove;
	private boolean steerNextMove;
	private float yRot;
	private float xRot;
	private float appliedYRot;
	private float appliedXRot;
	private float previousYRot;
	private float previousXRot;
	private boolean rotationKnown;
	private boolean snapRotationNextTick;
	private boolean onGround;
	private boolean horizontalCollision;
	private @Nullable Boolean sprinting;

	MotionReplayer(boolean snapTeleports) {
		this.snapTeleports = snapTeleports;
	}

	/** Takes the motion part of one recorded tick (several, if the recording caught up after lag). */
	void accept(Packet<?> packet) {
		pendingPackets.add(packet);
		switch (packet) {
			case ServerboundMovePlayerPacket move -> acceptMove(move);
			case ServerboundMoveVehiclePacket move -> vehicleMove = move;
			case ServerboundPlayerInputPacket in -> input.set(in.input());
			case ServerboundPlayerCommandPacket command -> acceptCommand(command);
			default -> {
			}
		}
	}

	/** Start of a client tick: the player gets the recorded keys and this tick's rotation. */
	void beforeTick(LocalPlayer player) {
		if (player.input != input) {
			player.input = input;
		}
		if (rotationKnown) {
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
		steerNextMove = target != null;
		steerVehicleNextMove = vehicleMove != null;
	}

	/** The player's first self-move this tick goes wherever the recording ends the tick. */
	Vec3 steer(LocalPlayer player, Vec3 delta) {
		if (!steerNextMove || target == null) {
			return delta;
		}
		steerNextMove = false;
		if (snapTeleports && target.distanceToSqr(player.position()) > TELEPORT_DIST_SQ) {
			return Vec3.ZERO;
		}
		return target.subtract(player.position());
	}

	/** The driven vehicle's first self-move this tick goes wherever the recorded vehicle ended the tick. */
	Vec3 steerVehicle(Entity vehicle, Vec3 delta) {
		if (!steerVehicleNextMove || vehicleMove == null) {
			return delta;
		}
		steerVehicleNextMove = false;
		return vehicleMove.movingTo().position().subtract(vehicle.position());
	}

	/** The vehicle the local player drives, if it rides one whose movement the client decides. */
	static @Nullable Entity drivenVehicle(LocalPlayer player) {
		Entity vehicle = player.getRootVehicle();
		return vehicle != player && vehicle.isLocalInstanceAuthoritative() ? vehicle : null;
	}

	/**
	 * End of the player's tick (where it would send its movement): pins the recorded position and
	 * state, then sends the recorded motion packets so other mods see what the server saw.
	 */
	void afterTick(LocalPlayer player) {
		if (player.isPassenger()) {
			pinVehicle(player);
		} else {
			pinPlayer(player);
		}
		targetThisTick = false;
		vehicleMove = null;
		if (sprinting != null) {
			player.setSprinting(sprinting);
		}
		for (Packet<?> packet : pendingPackets) {
			applyAbilities(player, packet);
			player.connection.send(packet);
		}
		pendingPackets.clear();
	}

	private void pinPlayer(LocalPlayer player) {
		if (target == null) {
			return;
		}
		Vec3 before = new Vec3(player.xo, player.yo, player.zo);
		boolean snap = snapTeleports && (serverTeleported || target.distanceToSqr(before) > TELEPORT_DIST_SQ);
		serverTeleported = false;
		player.setPos(target);
		if (snap) {
			player.xo = target.x;
			player.yo = target.y;
			player.zo = target.z;
			player.xOld = target.x;
			player.yOld = target.y;
			player.zOld = target.z;
			player.setDeltaMovement(Vec3.ZERO);
			teleportsSnapped++;
		} else {
			player.setDeltaMovement(target.subtract(before));
		}
		player.setOnGround(onGround);
		player.horizontalCollision = horizontalCollision;
	}

	/** Server sent a teleport/setback: drop stale pre-teleport target so steer() never pulls the player back. */
	void onServerTeleport() {
		target = null;
		targetThisTick = false;
		serverTeleported = true;
		if (snapTeleports) {
			rotationKnown = false;
			snapRotationNextTick = true;
		}
	}

	long teleportsSnapped() {
		return teleportsSnapped;
	}

	/**
	 * A riding player is never pinned: it sits on its vehicle. A position from before it got on
	 * would pull it back there after it gets off, so only one sent this very tick is kept.
	 */
	private void pinVehicle(LocalPlayer player) {
		if (!targetThisTick) {
			target = null;
		}
		Entity vehicle = drivenVehicle(player);
		if (vehicle == null || vehicleMove == null) {
			return;
		}
		vehicle.setPos(vehicleMove.movingTo().position());
		float vehicleYRot = shortestTarget(vehicle.yRotO, vehicleMove.movingTo().yRot());
		vehicle.setYRot(vehicleYRot);
		float vehicleXRot = vehicleMove.movingTo().xRot();
		if (Float.isFinite(vehicleXRot)) {
			vehicle.setXRot(Mth.clamp(vehicleXRot, -90.0F, 90.0F));
		}
		vehicle.setOnGround(vehicleMove.onGround());
		for (Entity passenger : vehicle.getIndirectPassengers()) {
			passenger.getVehicle().positionRider(passenger);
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

	/** After a respawn or dimension change the server places the player; recorded state starts over. */
	void reset() {
		target = null;
		targetThisTick = false;
		serverTeleported = false;
		vehicleMove = null;
		rotationKnown = false;
		snapRotationNextTick = false;
		sprinting = null;
		pendingPackets.clear();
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

	private void acceptMove(ServerboundMovePlayerPacket move) {
		if (move.hasPosition()) {
			target = new Vec3(move.getX(0), move.getY(0), move.getZ(0));
			targetThisTick = true;
		}
		if (move.hasRotation()) {
			float rawY = move.getYRot(yRot);
			float rawX = move.getXRot(xRot);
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
		onGround = move.isOnGround();
		horizontalCollision = move.horizontalCollision();
	}

	private void acceptCommand(ServerboundPlayerCommandPacket command) {
		switch (command.getAction()) {
			case START_SPRINTING -> sprinting = true;
			case STOP_SPRINTING -> sprinting = false;
			default -> {
			}
		}
	}

	private static void applyAbilities(LocalPlayer player, Packet<?> packet) {
		if (packet instanceof ServerboundPlayerAbilitiesPacket abilities) {
			player.getAbilities().flying = abilities.isFlying();
		} else if (packet instanceof ServerboundPlayerCommandPacket command
			&& command.getAction() == ServerboundPlayerCommandPacket.Action.START_FALL_FLYING && !player.isFallFlying()) {
			player.startFallFlying();
		}
	}
}
