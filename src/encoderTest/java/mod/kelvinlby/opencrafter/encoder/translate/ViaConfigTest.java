package mod.kelvinlby.opencrafter.encoder.translate;

import com.google.gson.JsonObject;
import mod.kelvinlby.opencrafter.encoder.config.ViaConfig;
import mod.kelvinlby.opencrafter.encoder.format.EncoderVersion;
import mod.kelvinlby.opencrafter.encoder.format.McrecHeader;
import mod.kelvinlby.opencrafter.encoder.format.Phase;
import mod.kelvinlby.opencrafter.encoder.format.Rec;
import mod.kelvinlby.opencrafter.encoder.format.Recording;
import mod.kelvinlby.opencrafter.encoder.format.SegmentWriter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;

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
