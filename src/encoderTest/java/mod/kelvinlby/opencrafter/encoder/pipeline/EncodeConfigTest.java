package mod.kelvinlby.opencrafter.encoder.pipeline;

import mod.kelvinlby.opencrafter.encoder.config.EncodeConfig;
import mod.kelvinlby.opencrafter.encoder.config.ViaConfig;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Config files only name what they change; settings no worker could encode fail before any job starts. */
class EncodeConfigTest {
	@Test
	void keysLeftOutKeepTheirDefaults() {
		EncodeConfig config = EncodeConfig.fromJson("{\"sceneFlow\": {\"precision\": \"q16\"}, \"depth\": {\"precision\": \"f32\"}}");
		assertEquals(864, config.width);
		assertEquals(480, config.height);
		assertEquals("q16", config.sceneFlow.precision);
		assertEquals(64.0, config.sceneFlow.q16Scale);
		assertEquals(3, config.sceneFlow.zstdLevel);
		assertEquals(16.0, config.opticalFlow.q16Scale);
		assertEquals("f32", config.depth.precision);
		assertEquals(3, config.depth.zstdLevel);
		assertTrue(config.useProfileMainHand);

		// Preprocess numeric defaults match tuned production values verbatim
		assertEquals(10.0, config.preprocess.maxDigReachBlocks);
		assertEquals(8.0, config.preprocess.maxActiveDigDistance);
		assertEquals(40, config.preprocess.maxIdleDigTicks);
		assertEquals(20, config.preprocess.inventoryCloseGraceTicks);
		assertEquals(20, config.preprocess.rotationLookaheadTicks);
		assertEquals(5.0, config.preprocess.teleportSnapDistance);
		assertEquals(-64, config.preprocess.minWorldY);
		assertEquals(320, config.preprocess.maxWorldY);

		// Via defaults
		assertTrue(config.via.enabled);
		assertEquals(0.001, config.via.maxFailureShare);
		assertEquals(10, config.via.minFailureAllowance);
		assertNull(config.via.cacheDir);
	}

	@Test
	void useProfileMainHandCanBeDisabled() {
		EncodeConfig config = EncodeConfig.fromJson("{\"useProfileMainHand\": false}").validated();
		assertFalse(config.useProfileMainHand);
	}

	@Test
	void survivesTheRoundTripToWorkers() {
		EncodeConfig config = new EncodeConfig();
		config.streams = List.of("rgb", "optical_flow", "scene_flow", "depth", "flow_occluded");
		config.preprocess.maxDigReachBlocks = 12.5;
		config.preprocess.rotationLookaheadTicks = 12;
		config.via.enabled = false;
		EncodeConfig copy = EncodeConfig.fromJson(config.toJson()).validated();
		assertEquals(config.streams, copy.streams);
		assertEquals(64.0, copy.sceneFlow.q16Scale);
		assertEquals(12.5, copy.preprocess.maxDigReachBlocks);
		assertEquals(12, copy.preprocess.rotationLookaheadTicks);
		assertFalse(copy.via.enabled);
	}

	@Test
	void rejectsTheOldFlowName() {
		EncodeConfig config = new EncodeConfig();
		config.streams = List.of("rgb", "flow");
		IllegalArgumentException error = assertThrows(IllegalArgumentException.class, config::validated);
		assertTrue(error.getMessage().contains("optical_flow"), error.getMessage());
	}

	@Test
	void rejectsFixedPointDepth() {
		EncodeConfig config = new EncodeConfig();
		config.depth.precision = "q16";
		assertThrows(IllegalArgumentException.class, config::validated);
	}

	@Test
	void preprocessOptionsAllowPartialOverridesAndMasterSwitch() {
		EncodeConfig partial = EncodeConfig.fromJson("{\"preprocess\": {\"rotationMerging\": false, \"maxDigReachBlocks\": 6.5}}").validated();
		assertTrue(partial.preprocess.enabled);
		assertTrue(partial.preprocess.slotPruningEnabled());
		assertFalse(partial.preprocess.rotationMergingEnabled());
		assertTrue(partial.preprocess.offhandAirplaceEnabled());
		assertEquals(6.5, partial.preprocess.maxDigReachBlocks);
		assertEquals(20, partial.preprocess.rotationLookaheadTicks);

		EncodeConfig disabled = EncodeConfig.fromJson("{\"preprocess\": {\"enabled\": false}}").validated();
		assertFalse(disabled.preprocess.slotPruningEnabled());
		assertFalse(disabled.preprocess.rotationMergingEnabled());
		assertFalse(disabled.preprocess.snapTeleportsEnabled());
	}

	@Test
	void validatesPreprocessNumericAndViaBounds() {
		EncodeConfig badReach = new EncodeConfig();
		badReach.preprocess.maxDigReachBlocks = 0.0;
		assertThrows(IllegalArgumentException.class, badReach::validated);

		EncodeConfig badLookahead = new EncodeConfig();
		badLookahead.preprocess.rotationLookaheadTicks = 0;
		assertThrows(IllegalArgumentException.class, badLookahead::validated);

		EncodeConfig badY = new EncodeConfig();
		badY.preprocess.minWorldY = 320;
		badY.preprocess.maxWorldY = 320;
		assertThrows(IllegalArgumentException.class, badY::validated);

		EncodeConfig badSnap = new EncodeConfig();
		badSnap.preprocess.teleportSnapDistance = -1.0;
		assertThrows(IllegalArgumentException.class, badSnap::validated);

		ViaConfig badVia = new ViaConfig();
		badVia.maxFailureShare = 1.5;
		assertThrows(IllegalArgumentException.class, badVia::validated);
	}
}
