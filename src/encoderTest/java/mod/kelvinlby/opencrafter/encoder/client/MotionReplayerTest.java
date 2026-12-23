package mod.kelvinlby.opencrafter.encoder.client;

import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MotionReplayerTest {
	@Test
	void shortestTargetAlwaysTakesSmallerAngularPathAcrossModuloWraps() {
		// [-180, 180) wrap clockwise: 179 -> -179 is +2 deg, not -358 deg
		assertEquals(181.0F, MotionReplayer.shortestTarget(179.0F, -179.0F), 1e-4F);
		// [-180, 180) wrap counterclockwise: -179 -> 179 is -2 deg, not +358 deg
		assertEquals(-181.0F, MotionReplayer.shortestTarget(-179.0F, 179.0F), 1e-4F);
		// [0, 360) wrap clockwise: 359 -> 1 is +2 deg, not -358 deg
		assertEquals(361.0F, MotionReplayer.shortestTarget(359.0F, 1.0F), 1e-4F);
		// [0, 360) wrap counterclockwise: 10 -> 350 is -20 deg, not +340 deg
		assertEquals(-10.0F, MotionReplayer.shortestTarget(10.0F, 350.0F), 1e-4F);
		// Sudden modulo reset of multi-turn yaw: 508.5 -> 148.5 is 0 deg delta
		assertEquals(508.5F, MotionReplayer.shortestTarget(508.5F, 148.5F), 1e-4F);
		// Non-finite input keeps current yaw safely
		assertEquals(42.0F, MotionReplayer.shortestTarget(42.0F, Float.NaN), 1e-4F);
		assertEquals(42.0F, MotionReplayer.shortestTarget(42.0F, Float.POSITIVE_INFINITY), 1e-4F);
	}

	@Test
	void interpolateYawIsMonotonicAlongShortestArcAcrossWrap() {
		float from = 175.0F;
		float to = -175.0F; // +10 deg clockwise
		float y0 = MotionReplayer.interpolateYaw(from, to, 0.0F);
		float y1 = MotionReplayer.interpolateYaw(from, to, 0.25F);
		float y2 = MotionReplayer.interpolateYaw(from, to, 0.5F);
		float y3 = MotionReplayer.interpolateYaw(from, to, 0.75F);
		float y4 = MotionReplayer.interpolateYaw(from, to, 1.0F);

		assertEquals(175.0F, y0, 1e-4F);
		assertEquals(177.5F, y1, 1e-4F);
		assertEquals(180.0F, y2, 1e-4F);
		assertEquals(182.5F, y3, 1e-4F);
		assertEquals(185.0F, y4, 1e-4F);

		// Counterclockwise across 0/360: 5 -> 355 is -10 deg
		assertEquals(0.0F, MotionReplayer.interpolateYaw(5.0F, 355.0F, 0.5F), 1e-4F);
		assertTrue(Math.abs(MotionReplayer.shortestDelta(from, to)) <= 180.0F);
	}

	@Test
	void replayLabelsUnwrapsModuloYawContinuously() {
		ReplayLabels labels = new ReplayLabels();
		labels.onTick(1, List.of(new ServerboundMovePlayerPacket.Rot(179.0F, 10.0F, true, false)));
		Map<String, Object> f0 = labels.takeForFrame(50_000);
		assertEquals(179.0F, (Float) f0.get("yaw"), 1e-4F);

		// Anarchy client wraps modulo to -179 deg (+2 deg turn)
		labels.onTick(1, List.of(new ServerboundMovePlayerPacket.Rot(-179.0F, 10.0F, true, false)));
		Map<String, Object> f1 = labels.takeForFrame(100_000);
		assertEquals(181.0F, (Float) f1.get("yaw"), 1e-4F);

		// Sudden modulo reset 181 -> -179 (same angle) produces 0 jump
		labels.onTick(1, List.of(new ServerboundMovePlayerPacket.Rot(-179.0F, 10.0F, true, false)));
		Map<String, Object> f2 = labels.takeForFrame(150_000);
		assertEquals(181.0F, (Float) f2.get("yaw"), 1e-4F);
	}
}
