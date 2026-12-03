package mod.kelvinlby.opencrafter.client.handview;

import mod.kelvinlby.opencrafter.client.worldblock.SectionRemesh;
import net.minecraft.world.InteractionHand;
import org.joml.Matrix4f;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MorphFlightTest {
	private static final double DURATION = 3;

	@Test
	void arrivesAtTheEndOfItsTravel() {
		MorphFlight flight = flight();
		assertFalse(flight.arriving(2));
		assertTrue(flight.arriving(3));
	}

	@Test
	void cutShortArrivesAtOnceAndIsDrawnOnItsBlock() {
		MorphFlight flight = flight();
		flight.cutShort();
		assertTrue(flight.arriving(1));
		assertEquals(1, flight.weight(1));
	}

	@Test
	void endsOnceAFrameDrewItOnTheFreshMesh() {
		MorphFlight flight = landed(SectionRemesh.none());
		assertFalse(flight.settledThisFrame(3.2));
		flight.tick(4, false);
		assertFalse(flight.done());
		assertTrue(flight.settledThisFrame(4.2));
		flight.tick(5, false);
		assertTrue(flight.done());
	}

	@Test
	void staysOnItsBlockUntilARecordedFrameSawItSettled() {
		MorphFlight flight = landed(SectionRemesh.none());
		flight.settledThisFrame(3.2);
		flight.settledThisFrame(3.4);
		flight.tick(4, true);
		assertFalse(flight.done());
		flight.noteSettledRecorded();
		flight.tick(5, true);
		assertTrue(flight.done());
	}

	@Test
	void endedEarlyIsDone() {
		MorphFlight flight = flight();
		flight.end();
		assertTrue(flight.done());
	}

	private static MorphFlight landed(SectionRemesh remesh) {
		MorphFlight flight = flight();
		flight.land(remesh, 3);
		assertFalse(flight.travelling());
		return flight;
	}

	private static MorphFlight flight() {
		return new MorphFlight(null, null, InteractionHand.MAIN_HAND, new Matrix4f(), 0, DURATION);
	}
}
