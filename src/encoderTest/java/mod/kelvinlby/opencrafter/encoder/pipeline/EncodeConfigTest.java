package mod.kelvinlby.opencrafter.encoder.pipeline;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
		EncodeConfig copy = EncodeConfig.fromJson(config.toJson()).validated();
		assertEquals(config.streams, copy.streams);
		assertEquals(64.0, copy.sceneFlow.q16Scale);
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
		EncodeConfig partial = EncodeConfig.fromJson("{\"preprocess\": {\"rotationMerging\": false}}").validated();
		assertTrue(partial.preprocess.enabled);
		assertTrue(partial.preprocess.slotPruningEnabled());
		assertFalse(partial.preprocess.rotationMergingEnabled());
		assertTrue(partial.preprocess.offhandAirplaceEnabled());

		EncodeConfig disabled = EncodeConfig.fromJson("{\"preprocess\": {\"enabled\": false}}").validated();
		assertFalse(disabled.preprocess.slotPruningEnabled());
		assertFalse(disabled.preprocess.rotationMergingEnabled());
		assertFalse(disabled.preprocess.snapTeleportsEnabled());
	}
}
