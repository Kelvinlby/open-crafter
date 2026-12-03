package mod.kelvinlby.opencrafter.client.handview;

import mod.kelvinlby.opencrafter.client.handview.anim.Travel;
import mod.kelvinlby.opencrafter.client.worldblock.SectionRemesh;
import mod.kelvinlby.opencrafter.client.worldblock.Settling;
import net.minecraft.client.renderer.item.ItemStackRenderState;
import net.minecraft.world.InteractionHand;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.jspecify.annotations.Nullable;

/**
 * One placed block's item flying from the hand into the block. Flights are independent, so blocks
 * placed in quick succession each get their own and several can be in the air at once.
 */
final class MorphFlight {
	private enum Phase {
		/** On its way; the block stays held back. */
		TRAVEL,
		/** At the block, drawn on it while the block is meshed again underneath, until it {@link Settling settled}. */
		LANDED,
		DONE
	}

	/** Longest stay on the block's fresh mesh waiting for a recorded frame (ticks); covers capture rates down to 4 Hz. */
	private static final double MAX_SETTLE_TICKS = 5;

	final BlockMorph.Target target;
	/** The model it is drawn with (the stack as it was before the click). */
	final ItemStackRenderState model;
	/** The hand it left. */
	final InteractionHand hand;
	/** Where it left the hand, in camera space without view bobbing, before the item's display transform. */
	final Matrix4f from;

	private final Travel travel = new Travel();
	private Phase phase = Phase.TRAVEL;
	private boolean cutShort;
	/** How far along the eye first saw where it really is; NaN until then (see {@code LaunchDepth}). */
	private float releasedAt = Float.NaN;
	private @Nullable Settling settling;

	MorphFlight(BlockMorph.Target target, ItemStackRenderState model, InteractionHand hand, Matrix4fc from, double now, double durationTicks) {
		this.target = target;
		this.model = model;
		this.hand = hand;
		this.from = new Matrix4f(from);
		travel.start(now, durationTicks);
	}

	/** Once per tick, while travelling: it reached its block (or was cut short) and should {@link #land}. */
	boolean arriving(double now) {
		return phase == Phase.TRAVEL && (cutShort || travel.arrived(now));
	}

	/** At its block, which the mesher was just told to draw again: {@code remesh} waits for that mesh. */
	void land(SectionRemesh remesh, double now) {
		settling = new Settling(remesh, now, MAX_SETTLE_TICKS);
		phase = Phase.LANDED;
	}

	/** Once per tick. {@code waitForRecord}: optical flow is captured, so stay until a recorded frame saw it settled. */
	void tick(double now, boolean waitForRecord) {
		if (phase == Phase.LANDED && settling.over(now, waitForRecord)) {
			phase = Phase.DONE;
		}
	}

	/** For the frame about to be drawn: it sits on the block's fresh mesh (see {@link Settling#settledThisFrame}). */
	boolean settledThisFrame(double now) {
		return phase == Phase.LANDED && settling.settledThisFrame(now);
	}

	/** A frame recorded for optical flow drew it settled. */
	void noteSettledRecorded() {
		if (settling != null) {
			settling.noteRecorded();
		}
	}

	/** The eye sees where it really is, {@code weight} of the way along: from now on nearer blocks may hide it. */
	void release(float weight) {
		if (Float.isNaN(releasedAt)) {
			releasedAt = weight;
		}
	}

	/** How far along it was released, NaN while it is not. */
	float releasedAt() {
		return releasedAt;
	}

	/** It went out of view on its way: it lands at the next tick instead of travelling on. */
	void cutShort() {
		cutShort = true;
	}

	/** Stops at once (the feature was switched off). */
	void end() {
		if (settling != null) {
			settling.cancel();
		}
		phase = Phase.DONE;
	}

	boolean travelling() {
		return phase == Phase.TRAVEL;
	}

	boolean done() {
		return phase == Phase.DONE;
	}

	/** How far along its way it is drawn: all the way once landed or cut short. */
	float weight(double now) {
		return phase == Phase.TRAVEL && !cutShort ? travel.weight(now) : 1;
	}
}
