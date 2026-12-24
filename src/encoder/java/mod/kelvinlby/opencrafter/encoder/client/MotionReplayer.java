package mod.kelvinlby.opencrafter.encoder.client;

import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerboundMoveVehiclePacket;
import net.minecraft.network.protocol.game.ServerboundPlayerAbilitiesPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerCommandPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerInputPacket;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * Moves the local player along the recorded path, delegating camera rotation interpolation to
 * {@link RotationTracker} and driven-vehicle steering to {@link VehicleMotion}.
 */
final class MotionReplayer {
	private static final double DEFAULT_TELEPORT_SNAP_DISTANCE = 5.0;

	private final boolean snapTeleports;
	private final double teleportDistSq;
	private final ReplayInput input = new ReplayInput();
	private final RotationTracker rotation = new RotationTracker();
	private final VehicleMotion vehicle = new VehicleMotion();
	private final List<Packet<?>> pendingPackets = new ArrayList<>();
	private @Nullable Vec3 target;
	private boolean targetThisTick;
	private boolean serverTeleported;
	private long teleportsSnapped;
	private boolean steerNextMove;
	private boolean onGround;
	private boolean horizontalCollision;
	private @Nullable Boolean sprinting;

	MotionReplayer(boolean snapTeleports) {
		this(snapTeleports, DEFAULT_TELEPORT_SNAP_DISTANCE);
	}

	MotionReplayer(boolean snapTeleports, double teleportSnapDistance) {
		this.snapTeleports = snapTeleports;
		this.teleportDistSq = teleportSnapDistance * teleportSnapDistance;
	}

	/** Takes the motion part of one recorded tick (several, if the recording caught up after lag). */
	void accept(Packet<?> packet) {
		pendingPackets.add(packet);
		switch (packet) {
			case ServerboundMovePlayerPacket move -> acceptMove(move);
			case ServerboundMoveVehiclePacket move -> vehicle.accept(move);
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
		rotation.beforeTick(player);
		steerNextMove = target != null;
		vehicle.beforeTick();
	}

	/** The player's first self-move this tick goes wherever the recording ends the tick. */
	Vec3 steer(LocalPlayer player, Vec3 delta) {
		if (!steerNextMove || target == null) {
			return delta;
		}
		steerNextMove = false;
		if (snapTeleports && target.distanceToSqr(player.position()) > teleportDistSq) {
			return Vec3.ZERO;
		}
		return target.subtract(player.position());
	}

	/** The driven vehicle's first self-move this tick goes wherever the recorded vehicle ended the tick. */
	Vec3 steerVehicle(Entity entity, Vec3 delta) {
		return vehicle.steer(entity, delta);
	}

	static @Nullable Entity drivenVehicle(LocalPlayer player) {
		return VehicleMotion.drivenVehicle(player);
	}

	/**
	 * End of the player's tick (where it would send its movement): pins the recorded position and
	 * state, then sends the recorded motion packets so other mods see what the server saw.
	 */
	void afterTick(LocalPlayer player) {
		if (player.isPassenger()) {
			if (!targetThisTick) {
				target = null;
			}
			vehicle.pin(player);
		} else {
			pinPlayer(player);
			vehicle.clearTick();
		}
		targetThisTick = false;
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
		boolean snap = snapTeleports && (serverTeleported || target.distanceToSqr(before) > teleportDistSq);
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
		rotation.onServerTeleport(snapTeleports);
	}

	long teleportsSnapped() {
		return teleportsSnapped;
	}

	void beforeFrame(LocalPlayer player, float partialTick) {
		rotation.beforeFrame(player, partialTick);
	}

	/** After a respawn or dimension change the server places the player; recorded state starts over. */
	void reset() {
		target = null;
		targetThisTick = false;
		serverTeleported = false;
		vehicle.reset();
		rotation.reset();
		sprinting = null;
		pendingPackets.clear();
	}

	static float shortestDelta(float from, float to) {
		return RotationTracker.shortestDelta(from, to);
	}

	static float shortestTarget(float current, float rawTarget) {
		return RotationTracker.shortestTarget(current, rawTarget);
	}

	static float interpolateYaw(float from, float to, float partialTick) {
		return RotationTracker.interpolateYaw(from, to, partialTick);
	}

	private void acceptMove(ServerboundMovePlayerPacket move) {
		if (move.hasPosition()) {
			target = new Vec3(move.getX(0), move.getY(0), move.getZ(0));
			targetThisTick = true;
		}
		if (move.hasRotation()) {
			rotation.accept(move.getYRot(rotation.currentYRot()), move.getXRot(rotation.currentXRot()));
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
