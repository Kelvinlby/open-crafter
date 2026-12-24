package mod.kelvinlby.opencrafter.api;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class BackendLifecycleTest {
	@Test
	void invokesAllListenersInRegistrationOrder() {
		BackendLifecycle lifecycle = new BackendLifecycle();
		List<String> events = new ArrayList<>();
		lifecycle.onLastDisconnect(() -> events.add("first"));
		lifecycle.onLastDisconnect(() -> events.add("second"));

		lifecycle.fireLastDisconnect();

		assertEquals(List.of("first", "second"), events);
	}

	@Test
	void isolatesExceptionsSoSubsequentListenersStillRun() {
		BackendLifecycle lifecycle = new BackendLifecycle();
		List<String> events = new ArrayList<>();
		lifecycle.onLastDisconnect(() -> events.add("before"));
		lifecycle.onLastDisconnect(() -> {
			throw new IllegalStateException("simulated failure");
		});
		lifecycle.onLastDisconnect(() -> events.add("after"));

		lifecycle.fireLastDisconnect();

		assertEquals(List.of("before", "after"), events);
	}
}
