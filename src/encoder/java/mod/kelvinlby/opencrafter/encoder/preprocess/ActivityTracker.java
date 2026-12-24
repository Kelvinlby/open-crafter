package mod.kelvinlby.opencrafter.encoder.preprocess;

import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerboundMoveVehiclePacket;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.util.List;

/** Tracks per-tick player movement, rotation, or in-world activity for auto-closing stuck inventory screens. */
final class ActivityTracker {
	private @Nullable Vec3 prevPos;
	private @Nullable Vec3 prevVehiclePos;
	private @Nullable Rotation prevRot;

	void reset() {
		prevPos = null;
		prevVehiclePos = null;
		prevRot = null;
	}

	void onServerTeleport() {
		prevPos = null;
		prevRot = null;
	}

	boolean detectActivity(List<Packet<?>> packets) {
		boolean moved = false;
		boolean rotated = false;
		boolean acted = false;
		for (Packet<?> p : packets) {
			if (p instanceof ServerboundMovePlayerPacket move) {
				if (move.hasPosition()) {
					Vec3 pos = new Vec3(move.getX(0), move.getY(0), move.getZ(0));
					if (PacketInspect.isFinite(pos)) {
						if (prevPos != null && pos.distanceToSqr(prevPos) > PacketInspect.MOVE_EPS_SQ) {
							moved = true;
						}
						prevPos = pos;
					}
				}
				if (move.hasRotation()) {
					Rotation rot = new Rotation(move.getYRot(0), move.getXRot(0));
					if (rot.isFinite()) {
						if (prevRot != null && rot.angularDistance(prevRot) > PacketInspect.ROT_EPS_DEG) {
							rotated = true;
						}
						prevRot = rot;
					}
				}
			} else if (p instanceof ServerboundMoveVehiclePacket veh) {
				Vec3 pos = veh.movingTo().position();
				if (prevVehiclePos != null && pos.distanceToSqr(prevVehiclePos) > PacketInspect.MOVE_EPS_SQ) {
					moved = true;
				}
				prevVehiclePos = pos;
			} else if (PacketInspect.isWorldAction(p)) {
				acted = true;
			}
		}
		return moved || rotated || acted;
	}
}
