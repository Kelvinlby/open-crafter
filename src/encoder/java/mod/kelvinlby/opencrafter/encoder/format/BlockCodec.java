package mod.kelvinlby.opencrafter.encoder.format;

import com.github.luben.zstd.Zstd;
import com.github.luben.zstd.ZstdException;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

/** Block payload codecs of the container: none, zlib deflate, zstd. */
public enum BlockCodec {
	NONE(McrecFormat.CODEC_NONE, "none"),
	DEFLATE(McrecFormat.CODEC_DEFLATE, "deflate"),
	ZSTD(McrecFormat.CODEC_ZSTD, "zstd");

	public final int id;
	public final String wireName;

	BlockCodec(int id, String wireName) {
		this.id = id;
		this.wireName = wireName;
	}

	public static BlockCodec byId(int id) throws IOException {
		for (BlockCodec codec : values()) {
			if (codec.id == id) {
				return codec;
			}
		}
		throw new IOException("Unknown block codec " + id);
	}

	void decompress(byte[] src, int length, byte[] out, int rawLength) throws IOException {
		switch (this) {
			case NONE -> {
				if (length != rawLength) {
					throw new IOException("uncompressed block length mismatch");
				}
				System.arraycopy(src, 0, out, 0, length);
			}
			case DEFLATE -> inflate(src, length, out, rawLength);
			case ZSTD -> {
				try {
					long written = Zstd.decompressByteArray(out, 0, rawLength, src, 0, length);
					if (written != rawLength) {
						throw new IOException("zstd block length mismatch");
					}
				} catch (ZstdException e) {
					throw new IOException("zstd block corrupt", e);
				}
			}
		}
	}

	public byte[] compress(byte[] src, int length, int level) {
		return switch (this) {
			case NONE -> Arrays.copyOf(src, length);
			case DEFLATE -> deflate(src, length, level);
			case ZSTD -> Zstd.compress(Arrays.copyOf(src, length), level);
		};
	}

	private static void inflate(byte[] src, int length, byte[] out, int rawLength) throws IOException {
		Inflater inflater = new Inflater();
		try {
			inflater.setInput(src, 0, length);
			int n = inflater.inflate(out, 0, rawLength);
			if (n != rawLength || !inflater.finished()) {
				throw new IOException("deflate block length mismatch: " + n);
			}
		} catch (DataFormatException e) {
			throw new IOException("deflate block corrupt", e);
		} finally {
			inflater.end();
		}
	}

	private static byte[] deflate(byte[] src, int length, int level) {
		Deflater deflater = new Deflater(level);
		try {
			deflater.setInput(src, 0, length);
			deflater.finish();
			ByteArrayOutputStream out = new ByteArrayOutputStream(length / 2 + 64);
			byte[] chunk = new byte[1 << 16];
			while (!deflater.finished()) {
				out.write(chunk, 0, deflater.deflate(chunk));
			}
			return out.toByteArray();
		} finally {
			deflater.end();
		}
	}
}
