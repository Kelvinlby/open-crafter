package mod.kelvinlby.opencrafter.encoder.client;

import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.protocol.game.ServerboundMoveVehiclePacket;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

/** Steers and pins client-authoritative driven vehicles (boats, horses) onto their recorded path. */
final class VehicleMotion {
	private @Nullable ServerboundMoveVehiclePacket vehicleMove;
	private boolean steerVehicleNextMove;

	void accept(ServerboundMoveVehiclePacket move) {
		this.vehicleMove = move;
	}

	void beforeTick() {
		steerVehicleNextMove = vehicleMove != null;
	}

	Vec3 steer(Entity vehicle, Vec3 delta) {
		if (!steerVehicleNextMove || vehicleMove == null) {
			return delta;
		}
		steerVehicleNextMove = false;
		return vehicleMove.movingTo().position().subtract(vehicle.position());
	}

	void pin(LocalPlayer player) {
		Entity vehicle = drivenVehicle(player);
		if (vehicle != null && vehicleMove != null) {
			vehicle.setPos(vehicleMove.movingTo().position());
			float vehicleYRot = RotationTracker.shortestTarget(vehicle.yRotO, vehicleMove.movingTo().yRot());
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
		vehicleMove = null;
	}

	void clearTick() {
		vehicleMove = null;
	}

	void reset() {
		vehicleMove = null;
		steerVehicleNextMove = false;
	}

	/** The vehicle the local player drives, if it rides one whose movement the client decides. */
	static @Nullable Entity drivenVehicle(LocalPlayer player) {
		Entity vehicle = player.getRootVehicle();
		return vehicle != player && vehicle.isLocalInstanceAuthoritative() ? vehicle : null;
	}
}
