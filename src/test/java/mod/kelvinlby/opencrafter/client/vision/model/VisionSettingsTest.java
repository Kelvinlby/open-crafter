package mod.kelvinlby.opencrafter.client.vision.model;

import mod.kelvinlby.opencrafter.core.config.ConfigStore;
import mod.kelvinlby.opencrafter.core.config.VisionConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VisionSettingsTest {
	@TempDir
	Path dir;

	@Test
	void defaultsToRgbAndConfiguredRate() {
		ConfigStore store = ConfigStore.load(dir.resolve("config.json"));
		VisionSettings settings = new VisionSettings(store);

		VisionSettings.Snapshot snap = settings.get();
		assertEquals(Set.of(VisionStream.RGB), snap.streams());
		assertTrue(snap.wants(VisionStream.RGB));
		assertFalse(snap.wantsFlow());
		assertFalse(snap.wantsSnapshots());
		assertEquals(VisionConfig.RateMode.FIXED_HZ, snap.rateMode());
		assertEquals(20.0, snap.fixedHz());
	}

	@Test
	void tracksStreamsFlowAndSnapshotsCorrectly() {
		ConfigStore store = ConfigStore.load(dir.resolve("config.json"));
		VisionSettings settings = new VisionSettings(store);

		settings.setStreams(List.of(VisionStream.DEPTH));
		assertTrue(settings.get().wantsSnapshots());
		assertFalse(settings.get().wantsFlow());

		settings.setStreams(List.of(VisionStream.RGB, VisionStream.OPTICAL_FLOW));
		assertTrue(settings.get().wantsSnapshots());
		assertTrue(settings.get().wantsFlow());

		settings.setStreams(List.of());
		assertTrue(settings.get().streams().isEmpty());
		assertFalse(settings.get().wantsSnapshots());
		assertFalse(settings.get().wantsFlow());
	}

	@Test
	void setRatePersistsAndClampsWhileUseRateDoesNotPersist() {
		Path file = dir.resolve("config.json");
		ConfigStore store = ConfigStore.load(file);
		VisionSettings settings = new VisionSettings(store);

		settings.setRate(VisionConfig.RateMode.TICK, 5000.0);
		assertEquals(VisionConfig.RateMode.TICK, settings.get().rateMode());
		assertEquals(VisionSettings.MAX_HZ, settings.get().fixedHz());
		assertEquals(VisionConfig.RateMode.TICK, ConfigStore.load(file).get().vision.rateMode);
		assertEquals(VisionSettings.MAX_HZ, ConfigStore.load(file).get().vision.fixedHz);

		double clamped = settings.useRate(VisionConfig.RateMode.MAX_FPS, 0.001);
		assertEquals(VisionSettings.MIN_HZ, clamped);
		assertEquals(VisionConfig.RateMode.MAX_FPS, settings.get().rateMode());
		assertEquals(VisionConfig.RateMode.TICK, ConfigStore.load(file).get().vision.rateMode);
	}

	@Test
	void clampHzRejectsInvalidRatesAndStreamLookupValidatesNames() {
		assertThrows(IllegalArgumentException.class, () -> VisionSettings.clampHz(0.0));
		assertThrows(IllegalArgumentException.class, () -> VisionSettings.clampHz(-5.0));
		assertThrows(IllegalArgumentException.class, () -> VisionSettings.clampHz(Double.NaN));
		assertThrows(IllegalArgumentException.class, () -> VisionSettings.clampHz(Double.POSITIVE_INFINITY));

		assertEquals(VisionStream.OPTICAL_FLOW, VisionStream.byWireName("OPTICAL_FLOW"));
		assertEquals(VisionStream.SCENE_FLOW, VisionStream.byWireName("scene_flow"));
		assertThrows(IllegalArgumentException.class, () -> VisionStream.byWireName("unknown"));
	}
}
