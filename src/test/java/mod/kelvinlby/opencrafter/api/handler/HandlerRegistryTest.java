package mod.kelvinlby.opencrafter.api.handler;

import mod.kelvinlby.opencrafter.api.ThreadAffinity;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HandlerRegistryTest {
	@Test
	void registersAndLooksUpHandlers() {
		HandlerRegistry registry = new HandlerRegistry();
		RequestHandler ping = args -> "pong";
		registry.register("core.ping", ThreadAffinity.ANY, ping);

		assertTrue(registry.find("core.ping").isPresent());
		HandlerRegistry.Entry entry = registry.find("core.ping").orElseThrow();
		assertEquals("core.ping", entry.op());
		assertEquals(ThreadAffinity.ANY, entry.affinity());
		assertEquals(ping, entry.handler());
		assertTrue(registry.find("missing").isEmpty());
		assertEquals(1, registry.all().size());
	}

	@Test
	void rejectsDuplicateOpRegistration() {
		HandlerRegistry registry = new HandlerRegistry();
		registry.register("dup.op", ThreadAffinity.MAIN, args -> null);
		assertThrows(IllegalStateException.class, () -> registry.register("dup.op", ThreadAffinity.ANY, args -> null));
	}
}
