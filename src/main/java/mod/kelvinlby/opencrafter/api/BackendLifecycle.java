package mod.kelvinlby.opencrafter.api;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** Notifies modules when the last backend connection goes away (e.g. to release held keys). */
public final class BackendLifecycle {
	private static final Logger LOGGER = LoggerFactory.getLogger("open-crafter/lifecycle");

	private final List<Runnable> lastDisconnectListeners = new CopyOnWriteArrayList<>();

	/** {@code listener} runs on a transport thread; hop to the main thread before touching game state. */
	public void onLastDisconnect(Runnable listener) {
		lastDisconnectListeners.add(listener);
	}

	public void fireLastDisconnect() {
		for (Runnable listener : lastDisconnectListeners) {
			try {
				listener.run();
			} catch (RuntimeException e) {
				LOGGER.error("Last-disconnect listener failed", e);
			}
		}
	}
}
