package mod.kelvinlby.opencrafter.encoder.preprocess;

import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ServerboundAttackPacket;
import net.minecraft.network.protocol.game.ServerboundContainerClickPacket;
import net.minecraft.network.protocol.game.ServerboundInteractPacket;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerboundMoveVehiclePacket;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerCommandPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerInputPacket;
import net.minecraft.network.protocol.game.ServerboundSetCarriedItemPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemOnPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemPacket;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

/** Shared packet classification, motion inspection, and rotation rewrite helpers for preprocess passes. */
final class PacketInspect {
	static final double MOVE_EPS_SQ = 1.0e-10;
	static final double ROT_EPS_DEG = 1.0e-4;

	record TickMotion(boolean stationary, @Nullable Vec3 endPos, boolean endMovingKeys, boolean endSneaking) {
	}

	private PacketInspect() {
	}

	static boolean isFinite(@Nullable Vec3 v) {
		return v != null && Double.isFinite(v.x) && Double.isFinite(v.y) && Double.isFinite(v.z);
	}

	static boolean isWorldAction(Packet<?> packet) {
		return packet instanceof ServerboundUseItemOnPacket
			|| packet instanceof ServerboundUseItemPacket
			|| packet instanceof ServerboundAttackPacket
			|| packet instanceof ServerboundInteractPacket
			|| packet instanceof ServerboundPlayerActionPacket;
	}

	static boolean hasWorldAction(List<Packet<?>> packets, int from, int to) {
		for (int i = from; i < to; i++) {
			if (isWorldAction(packets.get(i))) {
				return true;
			}
		}
		return false;
	}

	static boolean isTargetedWorldAction(Packet<?> packet) {
		if (packet instanceof ServerboundUseItemOnPacket
			|| packet instanceof ServerboundAttackPacket
			|| packet instanceof ServerboundInteractPacket) {
			return true;
		}
		if (packet instanceof ServerboundPlayerActionPacket action) {
			return switch (action.getAction()) {
				case START_DESTROY_BLOCK, CHANGE_DESTROY_DIRECTION, STOP_DESTROY_BLOCK -> true;
				default -> false;
			};
		}
		return false;
	}

	static boolean isBlockingDirectionalAction(Packet<?> packet) {
		if (packet instanceof ServerboundUseItemPacket) {
			return true;
		}
		if (packet instanceof ServerboundPlayerActionPacket action) {
			return switch (action.getAction()) {
				case DROP_ITEM, DROP_ALL_ITEMS, RELEASE_USE_ITEM, STAB -> true;
				default -> false;
			};
		}
		return false;
	}

	static boolean hasInventoryClick(List<Packet<?>> packets) {
		for (Packet<?> p : packets) {
			if (p instanceof ServerboundContainerClickPacket click && click.containerId() == 0) {
				return true;
			}
		}
		return false;
	}

	static int lastSlotIn(List<Packet<?>> packets, int from, int to, int initialSlot) {
		int slot = initialSlot;
		for (int i = from; i < to; i++) {
			if (packets.get(i) instanceof ServerboundSetCarriedItemPacket carried) {
				slot = carried.getSlot();
			}
		}
		return slot;
	}

	static Rotation rotationOf(Packet<?> packet) {
		ServerboundMovePlayerPacket move = (ServerboundMovePlayerPacket) packet;
		return new Rotation(move.getYRot(0), move.getXRot(0));
	}

	static @Nullable Rotation lastRotation(List<Packet<?>> packets) {
		for (int i = packets.size() - 1; i >= 0; i--) {
			if (packets.get(i) instanceof ServerboundMovePlayerPacket move && move.hasRotation()) {
				return rotationOf(move);
			}
		}
		return null;
	}

	static List<Integer> rotationPacketIndices(List<Packet<?>> packets) {
		List<Integer> indices = new ArrayList<>(2);
		for (int i = 0; i < packets.size(); i++) {
			if (packets.get(i) instanceof ServerboundMovePlayerPacket move && move.hasRotation()) {
				indices.add(i);
			}
		}
		return indices;
	}

	static boolean hasRotationBefore(List<Packet<?>> packets, int beforeIdx) {
		for (int i = 0; i < beforeIdx; i++) {
			if (packets.get(i) instanceof ServerboundMovePlayerPacket move && move.hasRotation()) {
				return true;
			}
		}
		return false;
	}

	static List<Packet<?>> replaceRotations(List<Packet<?>> packets, Rotation target) {
		List<Packet<?>> out = null;
		for (int i = 0; i < packets.size(); i++) {
			Packet<?> packet = packets.get(i);
			if (packet instanceof ServerboundMovePlayerPacket move && move.hasRotation()) {
				if (out == null) {
					out = new ArrayList<>(packets);
				}
				out.set(i, withRotation(move, target));
			}
		}
		return out == null ? packets : out;
	}

	static ServerboundMovePlayerPacket withRotation(ServerboundMovePlayerPacket move, Rotation target) {
		if (move.hasPosition()) {
			return new ServerboundMovePlayerPacket.PosRot(move.getX(0), move.getY(0), move.getZ(0),
				target.yaw(), target.pitch(), move.isOnGround(), move.horizontalCollision());
		}
		return new ServerboundMovePlayerPacket.Rot(target.yaw(), target.pitch(), move.isOnGround(), move.horizontalCollision());
	}

	static TickMotion inspectMotion(List<Packet<?>> packets, @Nullable Vec3 startPos,
									boolean startMovingKeys, boolean startSneaking) {
		Vec3 pos = startPos;
		boolean moved = false;
		boolean movingKeys = startMovingKeys;
		boolean anyMovingKeys = startMovingKeys;
		boolean sneaking = startSneaking;
		boolean poseChanged = false;

		for (Packet<?> packet : packets) {
			if (packet instanceof ServerboundMovePlayerPacket move && move.hasPosition()) {
				Vec3 nextPos = new Vec3(move.getX(0), move.getY(0), move.getZ(0));
				if (!isFinite(nextPos)) {
					moved = true;
					continue;
				}
				if (pos != null && nextPos.distanceToSqr(pos) > MOVE_EPS_SQ) {
					moved = true;
				}
				pos = nextPos;
			} else if (packet instanceof ServerboundMoveVehiclePacket) {
				moved = true;
			} else if (packet instanceof ServerboundPlayerInputPacket in) {
				var input = in.input();
				movingKeys = input.forward() || input.backward() || input.left() || input.right();
				if (movingKeys) {
					anyMovingKeys = true;
				}
				if (input.shift() != sneaking) {
					poseChanged = true;
					sneaking = input.shift();
				}
			} else if (packet instanceof ServerboundPlayerCommandPacket cmd
				&& cmd.getAction() == ServerboundPlayerCommandPacket.Action.START_FALL_FLYING) {
				poseChanged = true;
			}
		}
		return new TickMotion(!moved && !anyMovingKeys && !poseChanged, pos, movingKeys, sneaking);
	}
}
