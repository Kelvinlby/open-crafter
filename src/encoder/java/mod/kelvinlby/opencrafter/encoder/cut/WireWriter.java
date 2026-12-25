package mod.kelvinlby.opencrafter.encoder.cut;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Binary wire writer for synthesizing Minecraft 26.3 (protocol 777) state-sync packets.
 * Every synthesized packet format is verified against Minecraft's real codecs in unit tests.
 */
final class WireWriter {
	private final ByteArrayOutputStream out = new ByteArrayOutputStream(64);

	WireWriter writeByte(int v) {
		out.write(v & 0xFF);
		return this;
	}

	WireWriter writeBoolean(boolean v) {
		out.write(v ? 1 : 0);
		return this;
	}

	WireWriter writeShort(int v) {
		out.write((v >>> 8) & 0xFF);
		out.write(v & 0xFF);
		return this;
	}

	WireWriter writeInt(int v) {
		out.write((v >>> 24) & 0xFF);
		out.write((v >>> 16) & 0xFF);
		out.write((v >>> 8) & 0xFF);
		out.write(v & 0xFF);
		return this;
	}

	WireWriter writeLong(long v) {
		out.write((int) (v >>> 56) & 0xFF);
		out.write((int) (v >>> 48) & 0xFF);
		out.write((int) (v >>> 40) & 0xFF);
		out.write((int) (v >>> 32) & 0xFF);
		out.write((int) (v >>> 24) & 0xFF);
		out.write((int) (v >>> 16) & 0xFF);
		out.write((int) (v >>> 8) & 0xFF);
		out.write((int) v & 0xFF);
		return this;
	}

	WireWriter writeFloat(float v) {
		return writeInt(Float.floatToIntBits(v));
	}

	WireWriter writeDouble(double v) {
		return writeLong(Double.doubleToLongBits(v));
	}

	WireWriter writeVarInt(int value) {
		int v = value;
		while ((v & ~0x7F) != 0) {
			out.write((v & 0x7F) | 0x80);
			v >>>= 7;
		}
		out.write(v);
		return this;
	}

	WireWriter writeVarLong(long value) {
		long v = value;
		while ((v & ~0x7FL) != 0) {
			out.write((int) ((v & 0x7FL) | 0x80L));
			v >>>= 7;
		}
		out.write((int) v);
		return this;
	}

	WireWriter writeString(String s) {
		byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
		writeVarInt(bytes.length);
		out.write(bytes, 0, bytes.length);
		return this;
	}

	WireWriter writeBytes(byte[] bytes) {
		out.write(bytes, 0, bytes.length);
		return this;
	}

	byte[] toByteArray() {
		return out.toByteArray();
	}

	// ---- Synthesized MC 26.3 S2C packets ---------------------------------------------------------

	/** {@code ClientboundTeleportEntityPacket} with all-absolute fields ({@code relatives = 0}). */
	static byte[] s2cTeleportEntity(int entityId, WireReader.Vec3d pos, WireReader.Vec3d vel,
									float yRot, float xRot, boolean onGround) {
		return new WireWriter()
			.writeVarInt(Protocol777.S2C_TELEPORT_ENTITY)
			.writeVarInt(entityId)
			.writeDouble(pos.x()).writeDouble(pos.y()).writeDouble(pos.z())
			.writeDouble(vel.x()).writeDouble(vel.y()).writeDouble(vel.z())
			.writeFloat(yRot).writeFloat(xRot)
			.writeInt(0) // Relative.SET_STREAM_CODEC: 0 = all absolute
			.writeBoolean(onGround)
			.toByteArray();
	}

	/** {@code ClientboundRotateHeadPacket}. */
	static byte[] s2cRotateHead(int entityId, byte yHeadRot) {
		return new WireWriter()
			.writeVarInt(Protocol777.S2C_ROTATE_HEAD)
			.writeVarInt(entityId)
			.writeByte(yHeadRot)
			.toByteArray();
	}

	/** {@code ClientboundPlayerPositionPacket} with all-absolute fields ({@code relatives = 0}). */
	static byte[] s2cPlayerPosition(int teleportId, WireReader.Vec3d pos, WireReader.Vec3d vel,
									float yRot, float xRot) {
		return new WireWriter()
			.writeVarInt(Protocol777.S2C_PLAYER_POSITION)
			.writeVarInt(teleportId)
			.writeDouble(pos.x()).writeDouble(pos.y()).writeDouble(pos.z())
			.writeDouble(vel.x()).writeDouble(vel.y()).writeDouble(vel.z())
			.writeFloat(yRot).writeFloat(xRot)
			.writeInt(0) // Relative.SET_STREAM_CODEC: 0 = all absolute
			.toByteArray();
	}

	/** {@code ClientboundUpdateMobEffectPacket} with TPS-aged remaining duration. */
	static byte[] s2cUpdateMobEffect(int entityId, int effectRegistryId, int amplifier, int durationTicks, byte flags) {
		return new WireWriter()
			.writeVarInt(Protocol777.S2C_UPDATE_MOB_EFFECT)
			.writeVarInt(entityId)
			.writeVarInt(effectRegistryId)
			.writeVarInt(amplifier)
			.writeVarInt(durationTicks)
			.writeByte(flags)
			.toByteArray();
	}

	/** {@code ClientboundCooldownPacket} with TPS-aged remaining duration. */
	static byte[] s2cCooldown(String cooldownGroup, int durationTicks) {
		return new WireWriter()
			.writeVarInt(Protocol777.S2C_COOLDOWN)
			.writeString(cooldownGroup)
			.writeVarInt(durationTicks)
			.toByteArray();
	}

	/** {@code ClientboundSetBorderSizePacket}. */
	static byte[] s2cSetBorderSize(double size) {
		return new WireWriter()
			.writeVarInt(Protocol777.S2C_SET_BORDER_SIZE)
			.writeDouble(size)
			.toByteArray();
	}

	/** {@code ClientboundSetBorderLerpSizePacket}. */
	static byte[] s2cSetBorderLerpSize(double oldSize, double newSize, long lerpTimeMillis) {
		return new WireWriter()
			.writeVarInt(Protocol777.S2C_SET_BORDER_LERP_SIZE)
			.writeDouble(oldSize)
			.writeDouble(newSize)
			.writeVarLong(lerpTimeMillis)
			.toByteArray();
	}

	/** {@code ClientboundSetHeldSlotPacket}. */
	static byte[] s2cSetHeldSlot(int slot) {
		return new WireWriter()
			.writeVarInt(Protocol777.S2C_SET_HELD_SLOT)
			.writeVarInt(slot)
			.toByteArray();
	}

	/** {@code ClientboundGameEventPacket} (e.g. {@code LEVEL_CHUNKS_LOAD_START}). */
	static byte[] s2cGameEvent(int eventId, float param) {
		return new WireWriter()
			.writeVarInt(Protocol777.S2C_GAME_EVENT)
			.writeByte(eventId)
			.writeFloat(param)
			.toByteArray();
	}

	/** {@code ClientboundSetPassengersPacket}. */
	static byte[] s2cSetPassengers(int vehicleId, int[] passengerIds) {
		WireWriter w = new WireWriter()
			.writeVarInt(Protocol777.S2C_SET_PASSENGERS)
			.writeVarInt(vehicleId)
			.writeVarInt(passengerIds.length);
		for (int pid : passengerIds) {
			w.writeVarInt(pid);
		}
		return w.toByteArray();
	}

	// ---- Synthesized MC 26.3 C2S packets ---------------------------------------------------------

	static byte[] c2sPlayerLoaded() {
		return new WireWriter().writeVarInt(Protocol777.C2S_PLAYER_LOADED).toByteArray();
	}

	static byte[] c2sClientTickEnd() {
		return new WireWriter().writeVarInt(Protocol777.C2S_CLIENT_TICK_END).toByteArray();
	}

	static byte[] c2sPunch() {
		return new WireWriter().writeVarInt(Protocol777.C2S_PUNCH).toByteArray();
	}

	static byte[] c2sSetCarriedItem(int slot) {
		return new WireWriter()
			.writeVarInt(Protocol777.C2S_SET_CARRIED_ITEM)
			.writeShort(slot)
			.toByteArray();
	}

	static byte[] c2sContainerClose(int containerId) {
		return new WireWriter()
			.writeVarInt(Protocol777.C2S_CONTAINER_CLOSE)
			.writeVarInt(containerId)
			.toByteArray();
	}

	static byte[] c2sMovePlayerPosRot(double x, double y, double z, float yRot, float xRot,
									  boolean onGround, boolean horizontalCollision) {
		int flags = (onGround ? 1 : 0) | (horizontalCollision ? 2 : 0);
		return new WireWriter()
			.writeVarInt(Protocol777.C2S_MOVE_PLAYER_POS_ROT)
			.writeDouble(x).writeDouble(y).writeDouble(z)
			.writeFloat(yRot).writeFloat(xRot)
			.writeByte(flags)
			.toByteArray();
	}

	static byte[] c2sPlayerCommand(int entityId, int actionOrdinal) {
		return new WireWriter()
			.writeVarInt(Protocol777.C2S_PLAYER_COMMAND)
			.writeVarInt(entityId)
			.writeVarInt(actionOrdinal)
			.writeVarInt(0)
			.toByteArray();
	}

	static byte[] s2cKeepAlive(long id) {
		return new WireWriter()
			.writeVarInt(Protocol777.S2C_KEEP_ALIVE)
			.writeLong(id)
			.toByteArray();
	}
}
