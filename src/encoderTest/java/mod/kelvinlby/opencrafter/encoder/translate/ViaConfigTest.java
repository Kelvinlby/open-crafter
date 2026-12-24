package mod.kelvinlby.opencrafter.encoder.translate;

import com.google.gson.JsonObject;
import mod.kelvinlby.opencrafter.encoder.config.ViaConfig;
import mod.kelvinlby.opencrafter.encoder.format.AtomicFiles;
import mod.kelvinlby.opencrafter.encoder.format.EncoderVersion;
import mod.kelvinlby.opencrafter.encoder.format.McrecFormat;
import mod.kelvinlby.opencrafter.encoder.format.McrecHeader;
import mod.kelvinlby.opencrafter.encoder.format.Phase;
import mod.kelvinlby.opencrafter.encoder.format.Rec;
import mod.kelvinlby.opencrafter.encoder.format.Recording;
import mod.kelvinlby.opencrafter.encoder.format.RecordingReader;
import mod.kelvinlby.opencrafter.encoder.format.SegmentWriter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ViaConfigTest {
	@Test
	void validatesAllowanceAndFailureShare() {
		ViaConfig cfg = new ViaConfig().validated();
		assertTrue(cfg.enabled);
		assertEquals(10.0, cfg.maxAllowedFailures(100));
		assertEquals(25.0, cfg.maxAllowedFailures(25_000), 1e-6);

		cfg.maxFailureShare = 0.05;
		cfg.minFailureAllowance = 2;
		cfg.validated();
		assertEquals(5.0, cfg.maxAllowedFailures(100), 1e-6);

		ViaConfig invalidShare = new ViaConfig();
		invalidShare.maxFailureShare = -0.1;
		assertThrows(IllegalArgumentException.class, invalidShare::validated);

		ViaConfig invalidAllowance = new ViaConfig();
		invalidAllowance.minFailureAllowance = -1;
		assertThrows(IllegalArgumentException.class, invalidAllowance::validated);
	}

	@Test
	void rejectsNonNativeWhenDisabledAndPassesThroughNative(@TempDir Path dir) throws IOException {
		Path oldFile = dir.resolve("old.mcrec");
		writeMinimal(oldFile, 767);
		ViaConfig disabled = new ViaConfig();
		disabled.enabled = false;

		assertThrows(TranslationException.class, () -> RecordingTranslator.ensureNative(
			Recording.open(oldFile), dir.resolve("out.mcrec"), dir.resolve("via"), disabled));
		assertThrows(TranslationException.class, () -> ProtocolNormalizer.normalize(
			Recording.open(oldFile), dir.resolve("out2.mcrec"), EncoderVersion.protocolVersion(), EncoderVersion.minecraftVersion(), disabled));

		Path nativeFile = dir.resolve("native.mcrec");
		writeMinimal(nativeFile, EncoderVersion.protocolVersion());
		RecordingTranslator.Translated res = RecordingTranslator.ensureNative(
			Recording.open(nativeFile), dir.resolve("out-native.mcrec"), dir.resolve("via"), disabled);
		assertFalse(res.translated());
		assertEquals(nativeFile.toAbsolutePath(), res.playable());
	}

	@Test
	void atomicMoveReplacingOverwritesExistingTarget(@TempDir Path dir) throws IOException {
		Path src = dir.resolve("src.tmp");
		Path dst = dir.resolve("dst.dat");
		Files.writeString(dst, "old");
		Files.writeString(src, "new");
		AtomicFiles.moveReplacing(src, dst);
		assertFalse(Files.exists(src));
		assertEquals("new", Files.readString(dst));
	}

	@Test
	void concurrentTranslationOfSameTargetCoalescesWithoutStagingRace(@TempDir Path dir) throws Exception {
		Path oldFile = dir.resolve("old.mcrec");
		JsonObject h = new JsonObject();
		h.addProperty("formatVersion", 1);
		h.addProperty("serverProtocolVersion", 767);
		h.addProperty("minecraftVersion", "1.21.1");
		try (SegmentWriter w = new SegmentWriter(oldFile, new McrecHeader(h))) {
			for (int i = 0; i < 10; i++) {
				w.write(new Rec(McrecFormat.FLAG_GAP, i * 1000L, new byte[]{1, 1}));
			}
		}

		Path viaWork = dir.resolve("via");
		ViaRuntime.ensureStarted(viaWork);
		int threads = 6;
		ViaConfig via = new ViaConfig();

		// 1) Concurrent ProtocolNormalizer.normalize() to the exact same target path must not race on .pending.
		Path directTarget = dir.resolve("direct/out.mcrec");
		try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
			CountDownLatch start = new CountDownLatch(1);
			List<Future<ProtocolNormalizer.Result>> futures = new ArrayList<>();
			for (int i = 0; i < threads; i++) {
				futures.add(pool.submit((Callable<ProtocolNormalizer.Result>) () -> {
					start.await();
					return ProtocolNormalizer.normalize(Recording.open(oldFile), directTarget,
						EncoderVersion.protocolVersion(), EncoderVersion.minecraftVersion(), via);
				}));
			}
			start.countDown();
			for (Future<ProtocolNormalizer.Result> future : futures) {
				assertEquals(0, future.get().failed());
			}
		}
		assertTrue(Files.isRegularFile(directTarget));

		// 2) Concurrent RecordingTranslator.ensureNative() coalesces on per-target lock: exactly 1 translates, rest hit cache.
		Path cachedTarget = dir.resolve("cache/out.mcrec");
		int translatedFresh = 0;
		int cachedHits = 0;
		try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
			CountDownLatch start = new CountDownLatch(1);
			List<Future<RecordingTranslator.Translated>> futures = new ArrayList<>();
			for (int i = 0; i < threads; i++) {
				futures.add(pool.submit((Callable<RecordingTranslator.Translated>) () -> {
					start.await();
					return RecordingTranslator.ensureNative(Recording.open(oldFile), cachedTarget, viaWork, via);
				}));
			}
			start.countDown();
			for (Future<RecordingTranslator.Translated> future : futures) {
				RecordingTranslator.Translated res = future.get();
				assertTrue(res.translated());
				if (res.cached()) {
					cachedHits++;
				} else {
					translatedFresh++;
				}
			}
		}
		assertEquals(1, translatedFresh, "Expected exactly one thread to perform the translation");
		assertEquals(threads - 1, cachedHits, "Expected remaining threads to reuse the translated cache");
		try (RecordingReader reader = Recording.open(cachedTarget).reader()) {
			assertEquals(EncoderVersion.protocolVersion(), reader.header().protocolVersion());
		}
	}

	private static void writeMinimal(Path file, int protocol) throws IOException {
		JsonObject h = new JsonObject();
		h.addProperty("formatVersion", 1);
		h.addProperty("serverProtocolVersion", protocol);
		h.addProperty("minecraftVersion", protocol == 777 ? "26.3" : "1.21.1");
		try (SegmentWriter w = new SegmentWriter(file, new McrecHeader(h))) {
			w.write(Rec.packet(false, Phase.PLAY, 0, new byte[]{1}));
		}
	}
}
