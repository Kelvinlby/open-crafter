package mod.kelvinlby.opencrafter.client.handview;

import mod.kelvinlby.opencrafter.client.interaction.event.InteractionEvent;
import net.minecraft.world.InteractionHand;
import org.jspecify.annotations.Nullable;

/** Tracks right-click interactions per shown hand while awaiting confirmation by swing or outcome. */
final class PendingRightClicks {
	private final @Nullable InteractionEvent[] events = new InteractionEvent[2];
	private final long[] ticks = {Long.MIN_VALUE, Long.MIN_VALUE};

	void await(InteractionHand hand, InteractionEvent event, long tick) {
		int index = hand.ordinal();
		events[index] = event;
		ticks[index] = tick;
	}

	/** Claims and clears {@code event} if it is the right click currently waiting on {@code hand}. */
	boolean take(InteractionHand hand, InteractionEvent event) {
		int index = hand.ordinal();
		InteractionEvent pending = events[index];
		if (pending == null || pending.id() != event.id()) {
			return false;
		}
		events[index] = null;
		return true;
	}

	/** Claims and returns the waiting right click if it was sent on {@code tick}. */
	@Nullable InteractionEvent confirmOnSwing(InteractionHand hand, long tick) {
		int index = hand.ordinal();
		InteractionEvent pending = events[index];
		if (pending == null || ticks[index] != tick) {
			return null;
		}
		events[index] = null;
		return pending;
	}
}
