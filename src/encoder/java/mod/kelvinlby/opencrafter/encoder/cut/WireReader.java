package mod.kelvinlby.opencrafter.encoder.cut;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

/**
 * Strict, bounds-checked reader for Minecraft 26.3 (protocol 777) wire payloads.
 * Every malformed, truncated, or non-finite value throws {@link CutException} so callers fail fast.
 */
final class WireReader {
	private final byte[] buf;
	private int pos;
	private final int limit;

	WireReader(byte[] buf) {
		this(buf, 0, buf.length);
	}

	WireReader(byte[] buf, int offset, int length) {
		this.buf = buf;
		this.pos = offset;
		this.limit = offset + length;
	}

	int pos() {
		return pos;
	}

	int remaining() {
		return limit - pos;
	}

	void ensureReadable(int bytes) throws CutException {
		if (bytes < 0 || pos + bytes > limit) {
			throw new CutException("Truncated packet: need " + bytes + " bytes at offset " + pos + " (limit " + limit + ")");
		}
	}

	byte readByte() throws CutException {
		ensureReadable(1);
		return buf[pos++];
	}

	int readUnsignedByte() throws CutException {
		return readByte() & 0xFF;
	}

	boolean readBoolean() throws CutException {
		int b = readUnsignedByte();
		if (b != 0 && b != 1) {
			throw new CutException("Invalid boolean wire byte " + b + " at offset " + (pos - 1));
		}
		return b != 0;
	}

	short readShort() throws CutException {
		ensureReadable(2);
		int v = ((buf[pos] & 0xFF) << 8) | (buf[pos + 1] & 0xFF);
		pos += 2;
		return (short) v;
	}

	int readInt() throws CutException {
		ensureReadable(4);
		int v = ((buf[pos] & 0xFF) << 24)
			| ((buf[pos + 1] & 0xFF) << 16)
			| ((buf[pos + 2] & 0xFF) << 8)
			| (buf[pos + 3] & 0xFF);
		pos += 4;
		return v;
	}

	long readUnsignedInt() throws CutException {
		return readInt() & 0xFFFFFFFFL;
	}

	long readLong() throws CutException {
		ensureReadable(8);
		long v = ((long) (buf[pos] & 0xFF) << 56)
			| ((long) (buf[pos + 1] & 0xFF) << 48)
			| ((long) (buf[pos + 2] & 0xFF) << 40)
			| ((long) (buf[pos + 3] & 0xFF) << 32)
			| ((long) (buf[pos + 4] & 0xFF) << 24)
			| ((long) (buf[pos + 5] & 0xFF) << 16)
			| ((long) (buf[pos + 6] & 0xFF) << 8)
			| (buf[pos + 7] & 0xFFL);
		pos += 8;
		return v;
	}

	float readFloat() throws CutException {
		float v = Float.intBitsToFloat(readInt());
		if (!Float.isFinite(v)) {
			throw new CutException("Non-finite float in packet at offset " + (pos - 4));
		}
		return v;
	}

	double readDouble() throws CutException {
		double v = Double.longBitsToDouble(readLong());
		if (!Double.isFinite(v)) {
			throw new CutException("Non-finite double in packet at offset " + (pos - 8));
		}
		return v;
	}

	int readVarInt() throws CutException {
		int result = 0;
		for (int shift = 0; shift < 35; shift += 7) {
			int b = readUnsignedByte();
			result |= (b & 0x7F) << shift;
			if ((b & 0x80) == 0) {
				return result;
			}
		}
		throw new CutException("VarInt exceeds 5 bytes at offset " + pos);
	}

	long readVarLong() throws CutException {
		long result = 0;
		for (int shift = 0; shift < 70; shift += 7) {
			long b = readUnsignedByte();
			result |= (b & 0x7FL) << shift;
			if ((b & 0x80L) == 0) {
				return result;
			}
		}
		throw new CutException("VarLong exceeds 10 bytes at offset " + pos);
	}

	UUID readUuid() throws CutException {
		long most = readLong();
		long least = readLong();
		return new UUID(most, least);
	}

	String readString(int maxLen) throws CutException {
		int len = readVarInt();
		if (len < 0 || len > maxLen * 4) {
			throw new CutException("Implausible string byte length " + len);
		}
		ensureReadable(len);
		String s = new String(buf, pos, len, StandardCharsets.UTF_8);
		pos += len;
		return s;
	}

	byte[] readByteArray() throws CutException {
		int len = readVarInt();
		if (len < 0) {
			throw new CutException("Negative byte array length " + len);
		}
		ensureReadable(len);
		byte[] out = new byte[len];
		System.arraycopy(buf, pos, out, 0, len);
		pos += len;
		return out;
	}

	/** Reads a low-precision packed Vec3 matching {@code net.minecraft.network.LpVec3.read}. */
	Vec3d readLpVec3() throws CutException {
		int b0 = readUnsignedByte();
		if (b0 == 0) {
			return Vec3d.ZERO;
		}
		int b1 = readUnsignedByte();
		long b2345 = readUnsignedInt();
		long packed = (b2345 << 16) | ((long) b1 << 8) | b0;
		long scale = b0 & 3L;
		if ((b0 & 4) == 4) {
			scale |= (readVarInt() & 0xFFFFFFFFL) << 2;
		}
		double x = unpackLp(packed >> 3) * (double) scale;
		double y = unpackLp(packed >> 18) * (double) scale;
		double z = unpackLp(packed >> 33) * (double) scale;
		return new Vec3d(x, y, z);
	}

	private static double unpackLp(long bits) {
		return Math.min((double) (bits & 32767L), 32766.0) * 2.0 / 32766.0 - 1.0;
	}

	/** Unpacks chunk coordinates from a packed {@code BlockPos} long. */
	static long blockPosToChunkKey(long packedBlockPos) {
		int x = (int) (packedBlockPos >> 38);
		int z = (int) ((packedBlockPos << 26) >> 38);
		return chunkKey(x >> 4, z >> 4);
	}

	/** Unpacks chunk coordinates from a packed {@code SectionPos} long. */
	static long sectionPosToChunkKey(long packedSectionPos) {
		int sx = (int) (packedSectionPos >> 42);
		int sz = (int) ((packedSectionPos << 22) >> 42);
		return chunkKey(sx, sz);
	}

	/** Unpacks {@code ChunkPos} wire long (low 32 bits = x, high 32 bits = z). */
	static long chunkPosLongToKey(long packedChunkPos) {
		int x = (int) packedChunkPos;
		int z = (int) (packedChunkPos >>> 32);
		return chunkKey(x, z);
	}

	static long chunkKey(int cx, int cz) {
		return ((long) cz << 32) | (cx & 0xFFFFFFFFL);
	}

	static int chunkX(long key) {
		return (int) key;
	}

	static int chunkZ(long key) {
		return (int) (key >>> 32);
	}

	/** Exact 3D vector matching Minecraft's {@code Vec3} double precision and rotation math. */
	record Vec3d(double x, double y, double z) {
		static final Vec3d ZERO = new Vec3d(0.0, 0.0, 0.0);

		Vec3d xRot(float radians) {
			float cos = (float) Math.cos(radians);
			float sin = (float) Math.sin(radians);
			double ny = y * cos + z * sin;
			double nz = z * cos - y * sin;
			return new Vec3d(x, ny, nz);
		}

		Vec3d yRot(float radians) {
			float cos = (float) Math.cos(radians);
			float sin = (float) Math.sin(radians);
			double nx = x * cos + z * sin;
			double nz = z * cos - x * sin;
			return new Vec3d(nx, y, nz);
		}
	}

	/** Exact match to {@code net.minecraft.network.protocol.game.VecDeltaCodec}. */
	static Vec3d applyVecDelta(Vec3d base, short xa, short ya, short za) {
		if (xa == 0 && ya == 0 && za == 0) {
			return base;
		}
		double nx = xa == 0 ? base.x : (Math.round(base.x * 4096.0) + (long) xa) / 4096.0;
		double ny = ya == 0 ? base.y : (Math.round(base.y * 4096.0) + (long) ya) / 4096.0;
		double nz = za == 0 ? base.z : (Math.round(base.z * 4096.0) + (long) za) / 4096.0;
		return new Vec3d(nx, ny, nz);
	}

	/** Exact match to {@code Mth.unpackDegrees(byte)}. */
	static float unpackDegrees(byte packed) {
		return (packed * 360.0F) / 256.0F;
	}

	/** Exact match to {@code PositionMoveRotation.calculateAbsolute}. */
	record PosMoveRot(Vec3d pos, Vec3d vel, float yRot, float xRot) {
		static PosMoveRot read(WireReader r) throws CutException {
			Vec3d pos = new Vec3d(r.readDouble(), r.readDouble(), r.readDouble());
			Vec3d vel = new Vec3d(r.readDouble(), r.readDouble(), r.readDouble());
			float yRot = r.readFloat();
			float xRot = r.readFloat();
			return new PosMoveRot(pos, vel, yRot, xRot);
		}

		static PosMoveRot calculateAbsolute(PosMoveRot current, PosMoveRot change, int relMask) {
			double bx = (relMask & Protocol777.REL_X) != 0 ? current.pos.x : 0.0;
			double by = (relMask & Protocol777.REL_Y) != 0 ? current.pos.y : 0.0;
			double bz = (relMask & Protocol777.REL_Z) != 0 ? current.pos.z : 0.0;
			float byRot = (relMask & Protocol777.REL_Y_ROT) != 0 ? current.yRot : 0.0F;
			float bxRot = (relMask & Protocol777.REL_X_ROT) != 0 ? current.xRot : 0.0F;

			Vec3d newPos = new Vec3d(bx + change.pos.x, by + change.pos.y, bz + change.pos.z);
			float newYRot = byRot + change.yRot;
			float newXRot = Math.clamp(bxRot + change.xRot, -90.0F, 90.0F);

			Vec3d baseVel = current.vel;
			if ((relMask & Protocol777.REL_ROTATE_DELTA) != 0) {
				float dy = current.yRot - newYRot;
				float dx = current.xRot - newXRot;
				baseVel = baseVel.xRot((float) Math.toRadians(dx));
				baseVel = baseVel.yRot((float) Math.toRadians(dy));
			}
			double vx = (relMask & Protocol777.REL_DELTA_X) != 0 ? baseVel.x + change.vel.x : change.vel.x;
			double vy = (relMask & Protocol777.REL_DELTA_Y) != 0 ? baseVel.y + change.vel.y : change.vel.y;
			double vz = (relMask & Protocol777.REL_DELTA_Z) != 0 ? baseVel.z + change.vel.z : change.vel.z;
			return new PosMoveRot(newPos, new Vec3d(vx, vy, vz), newYRot, newXRot);
		}
	}
}
