package mod.kelvinlby.opencrafter.client.handview;

import com.mojang.blaze3d.vertex.PoseStack;
import mod.kelvinlby.opencrafter.client.handview.anim.RightClickPace;
import mod.kelvinlby.opencrafter.client.vision.VisionHooks;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.item.ItemStackRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.HumanoidArm;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Placed 3D blocks flying from the hand into place. Every placement launches its own
 * {@link MorphFlight}, independent of the hand's swing and of other flights, and its block is drawn
 * only once the flight lands. Flights are drawn with the world (see {@link FlightRenderer}); one
 * that leaves the view on its way lands at once.
 */
final class BlockFlights {
	/** A flight lasts this share of a swing, at the right click pace. */
	private static final double SWING_SHARE = 0.5;
	/** A hand pose older than this (ticks) is stale: the hand was not drawn holding an item since. */
	private static final long HAND_POSE_MAX_AGE = 1;

	private final HeldBackBlocks heldBack = new HeldBackBlocks();
	private final List<MorphFlight> flights = new ArrayList<>();
	/** Each hand's last drawn pose in camera space, and the tick it was drawn on: where a flight leaves from. */
	private final Matrix4f[] handPoses = {new Matrix4f(), new Matrix4f()};
	private final long[] handPoseTicks = {Long.MIN_VALUE, Long.MIN_VALUE};
	private HandFrame lastFrame = new HandFrame();
	private long ticks;

	/**
	 * Launches a flight into a placed block; false when its item cannot become the block (a flat icon,
	 * a special model). {@code swingTicks}: the swing's length the flight is timed by.
	 */
	boolean launch(LocalPlayer player, ClientLevel level, PlacedBlock placed, int swingTicks) {
		HumanoidArm arm = armOf(player, placed.hand());
		ItemStackRenderState model = ModelFaces.heldModel(player, placed.held(), arm);
		BlockMorph.Target target = BlockMorph.resolve(model, placed, level);
		if (target == null) {
			return false;
		}
		flights.add(new MorphFlight(target, model, placed.hand(), launchPose(placed.hand(), arm), ticks, RightClickPace.ticks(swingTicks * SWING_SHARE)));
		heldBack.holdBack(level, placed);
		return true;
	}

	/** Start of every client tick; {@code enabled}: the feature is on (off drops every flight). */
	void tick(boolean enabled) {
		ticks++;
		if (!enabled) {
			flights.forEach(MorphFlight::end);
			flights.clear();
		}
		boolean waitForRecord = VisionHooks.tracksMotion();
		for (MorphFlight flight : flights) {
			if (flight.arriving(ticks)) {
				flight.land(heldBack.reveal(flight.target.pos()), ticks);
			}
			flight.tick(ticks, waitForRecord);
		}
		flights.removeIf(MorphFlight::done);
		heldBack.revealAllBut(travellingBlocks());
	}

	/** Right before a held item is drawn: its pose, for flights launched from this hand. */
	void noteHandPose(InteractionHand hand, HandFrame frame, PoseStack pose) {
		lastFrame = frame;
		handPoses[hand.ordinal()].set(BlockMorph.cameraPose(frame, pose.last().pose()));
		handPoseTicks[hand.ordinal()] = ticks;
	}

	/** Submits every flight; call inside the level's feature submission. {@code bob}: the level's view bobbing. */
	void submit(SubmitNodeCollector collector, Vec3 camera, ClientLevel level, Matrix4fc bob, float partialTicks) {
		double now = ticks + partialTicks;
		FlightRenderer.View view = new FlightRenderer.View(camera, bob, level);
		for (MorphFlight flight : flights) {
			if (!flight.done()) {
				submitTracked(flight, collector, view, now);
			}
		}
	}

	/**
	 * Submits one flight as an object of its own for the vision sensor's flow; once settled on its
	 * block it hands its pixels over to the block. A flight out of view on its way is cut short.
	 */
	private static void submitTracked(MorphFlight flight, SubmitNodeCollector collector, FlightRenderer.View view, double now) {
		boolean settled = flight.settledThisFrame(now);
		boolean recorded = VisionHooks.beginWorldObject(flight, settled);
		try {
			float weight = flight.weight(now);
			boolean mustBeSeen = flight.travelling() && weight < 1;
			if (!FlightRenderer.submit(flight, weight, mustBeSeen, collector, view)) {
				flight.cutShort();
			} else if (recorded && settled) {
				flight.noteSettledRecorded();
			}
		} finally {
			VisionHooks.endOwner();
		}
	}

	/** What the chunk mesher draws at a position (any thread). */
	BlockState meshed(int x, int y, int z, BlockState real) {
		return heldBack.meshed(x, y, z, real);
	}

	/** Where a flight leaves {@code hand}: its last drawn pose, or the resting place when it held nothing. */
	private Matrix4f launchPose(InteractionHand hand, HumanoidArm arm) {
		int index = hand.ordinal();
		boolean fresh = ticks - handPoseTicks[index] <= HAND_POSE_MAX_AGE;
		return fresh ? new Matrix4f(handPoses[index]) : BlockMorph.restCameraPose(lastFrame, arm);
	}

	/** Blocks a flight is still on its way to, which stay held back. */
	private Set<BlockPos> travellingBlocks() {
		Set<BlockPos> blocks = new HashSet<>();
		for (MorphFlight flight : flights) {
			if (flight.travelling()) {
				blocks.add(flight.target.pos());
			}
		}
		return blocks;
	}

	private static HumanoidArm armOf(LocalPlayer player, InteractionHand hand) {
		return hand == InteractionHand.MAIN_HAND ? player.getMainArm() : player.getMainArm().getOpposite();
	}
}
