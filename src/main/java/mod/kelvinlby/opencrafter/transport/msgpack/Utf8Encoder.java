package mod.kelvinlby.opencrafter.transport.msgpack;

/** Allocation-free UTF-8 measurement and encoding directly into a caller-supplied byte array. */
final class Utf8Encoder {
	private Utf8Encoder() {
	}

	/** UTF-8 byte length; unpaired surrogates count as one byte ('?'). */
	static int encodedLength(CharSequence value) {
		int length = value.length();
		int bytes = 0;
		for (int i = 0; i < length; i++) {
			char c = value.charAt(i);
			if (c < 0x80 || Character.isSurrogate(c) && !isSurrogatePair(value, i)) {
				bytes += 1;
			} else if (c < 0x800) {
				bytes += 2;
			} else if (isSurrogatePair(value, i)) {
				bytes += 4;
				i++;
			} else {
				bytes += 3;
			}
		}
		return bytes;
	}

	/** Encodes {@code value} into {@code out} starting at {@code offset} and returns the new offset. */
	static int encode(CharSequence value, byte[] out, int offset) {
		int at = offset;
		int length = value.length();
		for (int i = 0; i < length; i++) {
			char c = value.charAt(i);
			if (c < 0x80) {
				out[at++] = (byte) c;
			} else if (c < 0x800) {
				out[at++] = (byte) (0xc0 | c >> 6);
				out[at++] = (byte) (0x80 | c & 0x3f);
			} else if (isSurrogatePair(value, i)) {
				int codePoint = Character.toCodePoint(c, value.charAt(++i));
				out[at++] = (byte) (0xf0 | codePoint >> 18);
				out[at++] = (byte) (0x80 | codePoint >> 12 & 0x3f);
				out[at++] = (byte) (0x80 | codePoint >> 6 & 0x3f);
				out[at++] = (byte) (0x80 | codePoint & 0x3f);
			} else if (Character.isSurrogate(c)) {
				out[at++] = '?';
			} else {
				out[at++] = (byte) (0xe0 | c >> 12);
				out[at++] = (byte) (0x80 | c >> 6 & 0x3f);
				out[at++] = (byte) (0x80 | c & 0x3f);
			}
		}
		return at;
	}

	private static boolean isSurrogatePair(CharSequence value, int index) {
		return Character.isHighSurrogate(value.charAt(index))
			&& index + 1 < value.length()
			&& Character.isLowSurrogate(value.charAt(index + 1));
	}
}
