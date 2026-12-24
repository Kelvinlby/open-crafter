package mod.kelvinlby.opencrafter.client.worldblock;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class WorldBlockHooksTest {
	@BeforeEach
	@AfterEach
	void resetHooks() {
		WorldBlockHooks.resetForTest();
	}

	@Test
	void emptyHooksReturnOriginalStateAndAllowSubmit() {
		assertNull(WorldBlockHooks.meshedState(1, 2, 3, null));
		assertDoesNotThrow(() -> WorldBlockHooks.submitWorld(null, null));
	}

	@Test
	void nullRegistrationsAreRejectedWithoutAffectingHooks() {
		assertThrows(NullPointerException.class, () -> WorldBlockHooks.registerMeshOverride(null));
		assertThrows(NullPointerException.class, () -> WorldBlockHooks.registerWorldSubmitter(null));
		assertNull(WorldBlockHooks.meshedState(0, 0, 0, null));
		assertDoesNotThrow(() -> WorldBlockHooks.submitWorld(null, null));
	}

	@Test
	void meshOverridesAndSubmittersRunInRegistrationOrder() {
		List<String> calls = new ArrayList<>();
		WorldBlockHooks.registerMeshOverride((x, y, z, state) -> {
			calls.add("override1:" + x + "," + y + "," + z);
			return state;
		});
		WorldBlockHooks.registerMeshOverride((x, y, z, state) -> {
			calls.add("override2:" + x + "," + y + "," + z);
			return state;
		});
		WorldBlockHooks.registerWorldSubmitter((collector, camera) -> calls.add("submit1"));
		WorldBlockHooks.registerWorldSubmitter((collector, camera) -> calls.add("submit2"));

		assertNull(WorldBlockHooks.meshedState(4, 65, -7, null));
		WorldBlockHooks.submitWorld(null, null);

		assertEquals(List.of("override1:4,65,-7", "override2:4,65,-7", "submit1", "submit2"), calls);
	}
}
