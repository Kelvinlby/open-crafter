package mod.kelvinlby.opencrafter.encoder.format;

import org.jspecify.annotations.Nullable;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;

/** Unsigned LEB128 varints, as the container and the Minecraft protocol use them. */
public final class VarInts {
	/** Result of decoding a varint from a byte array: its value and the offset immediately after it. */
	public record Decoded(int value, int nextOffset) {
	}

	private VarInts() {
	}

	/** Reads a varint at {@code offset}; -1 if it is malformed or runs off the end. */
	public static int peekVarInt(byte[] data, int offset) {
		Decoded decoded = readVarInt(data, offset);
		return decoded == null ? -1 : decoded.value();
	}

	/** Decodes a varint at {@code offset}, or returns {@code null} if malformed or truncated. */
	public static @Nullable Decoded readVarInt(byte[] data, int offset) {
		int result = 0;
		for (int i = 0; i < 5 && offset + i < data.length; i++) {
			int b = data[offset + i] & 0xFF;
			result |= (b & 0x7F) << (7 * i);
			if ((b & 0x80) == 0) {
				return new Decoded(result, offset + i + 1);
			}
		}
		return null;
	}

	/** Reads a varint from {@code in}, advancing its position; throws on malformed varint. */
	public static int readVarInt(ByteBuffer in) {
		int result = 0;
		for (int shift = 0; shift < 35; shift += 7) {
			byte b = in.get();
			result |= (b & 0x7F) << shift;
			if (b >= 0) {
				return result;
			}
		}
		throw new IllegalArgumentException("Invalid VarInt");
	}

	public static void writeVarInt(ByteArrayOutputStream out, int value) {
		writeVarLong(out, value & 0xFFFFFFFFL);
	}

	public static void writeVarLong(ByteArrayOutputStream out, long value) {
		while ((value & ~0x7FL) != 0) {
			out.write((int) (value & 0x7F) | 0x80);
			value >>>= 7;
		}
		out.write((int) value);
	}
}
