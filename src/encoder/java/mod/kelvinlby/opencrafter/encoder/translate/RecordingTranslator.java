package mod.kelvinlby.opencrafter.encoder.translate;

import mod.kelvinlby.opencrafter.encoder.config.ViaConfig;
import mod.kelvinlby.opencrafter.encoder.format.EncoderVersion;
import mod.kelvinlby.opencrafter.encoder.format.McrecHeader;
import mod.kelvinlby.opencrafter.encoder.format.Recording;
import mod.kelvinlby.opencrafter.encoder.format.RecordingReader;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Shared cached Via translation for recordings across encoding, streaming prep, quality filtering,
 * and gameplay labeling. Enforces {@link ViaConfig} and checks modification times across every
 * backing segment of the source recording.
 */
public final class RecordingTranslator {
	private static final ConcurrentHashMap<Path, Object> TARGET_LOCKS = new ConcurrentHashMap<>();

	public record Translated(Path playable, boolean translated, boolean cached, ProtocolNormalizer.@Nullable Result result) {
	}

	private RecordingTranslator() {
	}

	/** Ensures {@code recording} is readable in the native protocol, translating into {@code targetFile} if needed. */
	public static Translated ensureNative(Recording recording, Path targetFile, Path viaWorkDir, ViaConfig via) throws IOException {
		McrecHeader header;
		try (RecordingReader reader = recording.reader()) {
			header = reader.header();
		}
		return ensureNative(recording, header, targetFile, viaWorkDir, via);
	}

	/** Overload when the caller already parsed the recording's {@link McrecHeader}. */
	public static Translated ensureNative(Recording recording, McrecHeader header, Path targetFile,
										  Path viaWorkDir, ViaConfig via) throws IOException {
		return ensureNative(recording, header, targetFile, viaWorkDir, via,
			EncoderVersion.protocolVersion(), EncoderVersion.minecraftVersion());
	}

	public static Translated ensureNative(Recording recording, McrecHeader header, Path targetFile,
										  Path viaWorkDir, ViaConfig via,
										  int nativeProtocol, String nativeVersionName) throws IOException {
		via.validated();
		if (!ProtocolNormalizer.needsTranslation(header, nativeProtocol)) {
			return new Translated(recording.path().toAbsolutePath(), false, false, null);
		}
		if (!via.enabled) {
			throw new TranslationException("Via translation is disabled; recording uses protocol "
				+ header.protocolVersion() + " (" + header.minecraftVersion() + ") instead of " + nativeProtocol, null);
		}
		Path target = canonicalTarget(targetFile);
		Object lock = TARGET_LOCKS.computeIfAbsent(target, ignored -> new Object());
		synchronized (lock) {
			if (Files.isRegularFile(target) && Files.getLastModifiedTime(target).compareTo(recording.latestModifiedTime()) >= 0) {
				return new Translated(target, true, true, null);
			}
			Path parent = target.getParent();
			if (parent != null) {
				Files.createDirectories(parent);
			}
			ViaRuntime.ensureStarted(viaWorkDir);
			ProtocolNormalizer.Result result = ProtocolNormalizer.normalize(recording, target, nativeProtocol, nativeVersionName, via);
			return new Translated(target, true, false, result);
		}
	}

	private static Path canonicalTarget(Path targetFile) throws IOException {
		Path normalized = targetFile.toAbsolutePath().normalize();
		Path parent = normalized.getParent();
		Path fileName = normalized.getFileName();
		if (parent != null && fileName != null && Files.exists(parent)) {
			return parent.toRealPath().resolve(fileName);
		}
		return normalized;
	}

	/** Resolves the cache root directory, preferring {@link ViaConfig#cacheDir} when configured. */
	public static Path resolveCacheDir(ViaConfig via, Path defaultDir) {
		if (via.cacheDir != null && !via.cacheDir.isBlank()) {
			return Path.of(via.cacheDir).toAbsolutePath().normalize();
		}
		return defaultDir.toAbsolutePath().normalize();
	}

	/** Deterministic, collision-free cache file path for a recording under {@code cacheDir}. */
	public static Path cacheTarget(Path cacheDir, Path recordingPath) {
		String key = recordingPath.toAbsolutePath().normalize().toString();
		String hash = shortSha256(key);
		return cacheDir.resolve(Recording.baseName(recordingPath) + "-" + hash + ".mcrec");
	}

	private static String shortSha256(String text) {
		try {
			byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
			return HexFormat.of().formatHex(digest, 0, 8);
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}
}
