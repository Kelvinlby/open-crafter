package mod.kelvinlby.opencrafter.encoder.format;

import java.lang.reflect.Method;

/**
 * Target Minecraft version metadata for the recording encoder.
 *
 * <p>Uses optional reflective lookup of {@code net.minecraft.SharedConstants} when Minecraft is on
 * the classpath so lower layers ({@code format}, {@code config}, {@code translate}, {@code quality},
 * {@code output}, {@code pipeline}) never statically import Minecraft classes.
 */
public final class EncoderVersion {
	public static final int PROTOCOL_VERSION = 777;
	public static final String MINECRAFT_VERSION = "26.3";
	public static final int DATA_VERSION = 5023;

	private static volatile Detected cached;

	private record Detected(int protocolVersion, String minecraftVersion, int dataVersion) {
	}

	private EncoderVersion() {
	}

	public static int protocolVersion() {
		return detect().protocolVersion();
	}

	public static String minecraftVersion() {
		return detect().minecraftVersion();
	}

	public static int dataVersion() {
		return detect().dataVersion();
	}

	private static Detected detect() {
		Detected result = cached;
		if (result != null) {
			return result;
		}
		synchronized (EncoderVersion.class) {
			if (cached != null) {
				return cached;
			}
			cached = probeSharedConstants();
			return cached;
		}
	}

	private static Detected probeSharedConstants() {
		try {
			Class<?> shared = Class.forName("net.minecraft.SharedConstants");
			Method tryDetect = shared.getMethod("tryDetectVersion");
			tryDetect.invoke(null);
			int protocol = (Integer) shared.getMethod("getProtocolVersion").invoke(null);
			Object version = shared.getMethod("getCurrentVersion").invoke(null);
			String name = (String) version.getClass().getMethod("name").invoke(version);
			Object dataVer = version.getClass().getMethod("dataVersion").invoke(version);
			int data = (Integer) dataVer.getClass().getMethod("version").invoke(dataVer);
			return new Detected(protocol, name, data);
		} catch (Throwable ignored) {
			return new Detected(PROTOCOL_VERSION, MINECRAFT_VERSION, DATA_VERSION);
		}
	}
}
