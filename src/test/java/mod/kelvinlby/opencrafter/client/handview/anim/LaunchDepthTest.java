package mod.kelvinlby.opencrafter.client.handview.anim;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LaunchDepthTest {
	@Test
	void staysAtHandDistanceUntilReleased() {
		assertEquals(LaunchDepth.HAND_DISTANCE, 1.2F * LaunchDepth.scale(0, Float.NaN, 1.2F), 1e-6);
		assertEquals(LaunchDepth.HAND_DISTANCE, 3F * LaunchDepth.scale(0.6F, Float.NaN, 3F), 1e-6);
	}

	@Test
	void isAtItsTrueDistanceOnceEasedOut() {
		assertEquals(1, LaunchDepth.scale(0.3F + LaunchDepth.EASE_OUT, 0.3F, 3), 1e-6);
		assertEquals(1, LaunchDepth.scale(1, 0.3F, 3), 1e-6);
	}

	@Test
	void easesOutFromWhereItWasReleased() {
		float atRelease = LaunchDepth.scale(0.4F, 0.4F, 2);
		float later = LaunchDepth.scale(0.5F, 0.4F, 2);
		assertEquals(LaunchDepth.scale(0.4F, Float.NaN, 2), atRelease, 1e-6);
		assertTrue(atRelease < later && later < 1);
	}

	@Test
	void neverPushesAwayWhatIsAlreadyNearer() {
		assertEquals(1, LaunchDepth.scale(0, Float.NaN, 0.1F), 1e-6);
	}
}
