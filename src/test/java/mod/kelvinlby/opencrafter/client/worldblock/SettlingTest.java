package mod.kelvinlby.opencrafter.client.worldblock;

import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SettlingTest {
	private static final BlockPos POS = new BlockPos(17, 64, -3);
	private static final long SECTION = SectionPos.blockToSection(POS.asLong());

	@Test
	void staysUntilTheBlocksSectionIsMeshedAfterTheChange() {
		SectionRemesh remesh = SectionRemesh.from(POS);
		Settling settling = new Settling(remesh, 0, 5);
		SectionRemesh.onMeshLive(SECTION, Long.MIN_VALUE);
		assertFalse(settling.settledThisFrame(0.5));
		assertFalse(settling.settledThisFrame(0.7));
		assertFalse(settling.over(1, false));
		SectionRemesh.onMeshLive(SECTION, Long.MAX_VALUE);
		assertFalse(settling.settledThisFrame(1.2), "the frame noticing the mesh may have been prepared before it went live");
		assertTrue(settling.settledThisFrame(1.4));
		assertTrue(settling.over(2, false));
	}

	@Test
	void anotherSectionsMeshDoesNotCount() {
		SectionRemesh remesh = SectionRemesh.from(POS);
		SectionRemesh.onMeshLive(SECTION + 1, Long.MAX_VALUE);
		assertFalse(remesh.meshed());
		remesh.cancel();
	}

	@Test
	void waitsForARecordedFrameWhenFlowIsCaptured() {
		Settling settling = new Settling(SectionRemesh.none(), 0, 5);
		settling.settledThisFrame(0.2);
		settling.settledThisFrame(0.4);
		assertFalse(settling.over(1, true));
		settling.noteRecorded();
		assertTrue(settling.over(1, true));
	}

	@Test
	void givesUpWaitingForARecordedFrame() {
		Settling settling = new Settling(SectionRemesh.none(), 0, 5);
		settling.settledThisFrame(0.2);
		settling.settledThisFrame(0.4);
		assertFalse(settling.over(5, true));
		assertTrue(settling.over(5.4, true));
	}

	@Test
	void givesUpOnAMeshThatNeverComes() {
		SectionRemesh remesh = SectionRemesh.from(POS);
		Settling settling = new Settling(remesh, 0, 5);
		assertFalse(settling.over(44, false));
		assertTrue(settling.over(45, false));
		settling.cancel();
	}
}
