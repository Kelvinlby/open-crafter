package mod.kelvinlby.opencrafter.client.handview;

import com.mojang.blaze3d.vertex.PoseStack;
import mod.kelvinlby.opencrafter.client.handview.anim.LaunchDepth;
import mod.kelvinlby.opencrafter.client.handview.anim.PoseBlend;
import mod.kelvinlby.opencrafter.client.worldblock.TempBlockRenderer;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.LightCoordsUtil;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Vector3f;

/**
 * Draws a {@link MorphFlight} in the level's feature submission, so it is shaded, lit and hidden
 * behind nearer geometry like the world (shader packs included), and lands as exactly what the
 * chunk mesh then shows. Blends in camera space (as the world draws it, without view bobbing):
 * from where it left the hand to its block. It leaves the hand in front of everything, as the hand
 * is drawn, and is hidden by nearer blocks once the eye could see where it really is (see
 * {@link LaunchDepth}).
 */
final class FlightRenderer {
	private static final Matrix4fc IN_PLACE = new Matrix4f();

	/** The level being drawn: its camera position, its view bobbing (camera space) and the level itself. */
	record View(Vec3 camera, Matrix4fc bob, ClientLevel level) {
	}

	private FlightRenderer() {
	}

	/**
	 * Submits a flight {@code weight} of the way to its block. {@code mustBeSeen}: nothing is drawn and
	 * false returned when its centre is out of view.
	 */
	static boolean submit(MorphFlight flight, float weight, boolean mustBeSeen, SubmitNodeCollector collector, View world) {
		BlockMorph.Target target = flight.target;
		Vec3 camera = world.camera();
		ClientLevel level = world.level();
		if (weight >= 1 && target.sameShape()) {
			// Landed: exactly where the chunk mesh draws the block, so the two coincide to the bit
			TempBlockRenderer.submit(target.pos(), target.state(), quad -> IN_PLACE, collector, camera, level);
			return true;
		}
		Matrix4f view = HandSpace.viewRotation();
		Vector3f offset = offsetFromCamera(target.pos(), camera);
		Matrix4f display = BlockMorph.displayTransform(flight.model);
		Matrix4f from = new Matrix4f(flight.from).mul(display);
		Matrix4f to = new Matrix4f(view).translate(offset).mul(target.modelToBlock());
		Matrix4f inCamera = PoseBlend.blend(from, to, weight, target.centre());
		Vector3f centre = inCamera.transformPosition(new Vector3f(target.centre()));
		if (mustBeSeen && !HandSpace.onScreen(centre)) {
			return false;
		}
		Matrix4f toWorld = new Matrix4f(view).invert();
		if (inSight(world, toWorld.transformPosition(new Vector3f(centre)), target.pos())) {
			flight.release(weight);
		}
		Matrix4f drawn = towardEye(world.bob(), centre, weight, flight.releasedAt()).mul(inCamera);
		Matrix4f inWorld = toWorld.mul(drawn);
		if (target.sameShape()) {
			submitBlockModel(target, inWorld, offset, collector, camera, level);
		} else {
			submitItemModel(flight, inWorld.mul(display.invert()), collector, level);
		}
		return true;
	}

	/**
	 * Whether the eye sees the point {@code offset} from it (world axes): no block that hides what is
	 * behind it lies in between, other than the flight's own {@code target}.
	 */
	private static boolean inSight(View world, Vector3f offset, BlockPos target) {
		Vec3 eye = world.camera();
		Vec3 point = eye.add(offset.x, offset.y, offset.z);
		BlockHitResult hit = world.level().clip(new ClipContext(eye, point, ClipContext.Block.VISUAL, ClipContext.Fluid.NONE, CollisionContext.empty()));
		return hit.getType() == HitResult.Type.MISS || hit.getBlockPos().equals(target);
	}

	/**
	 * Shrinks about the eye as the level is drawn (after view bobbing) by {@link LaunchDepth}: the
	 * flight stays put on screen and only comes nearer. {@code centre}: its centre in camera space.
	 */
	private static Matrix4f towardEye(Matrix4fc bob, Vector3f centre, float weight, float releasedAt) {
		Vector3f eye = new Matrix4f(bob).invert().transformPosition(new Vector3f());
		float scale = LaunchDepth.scale(weight, releasedAt, centre.distance(eye));
		return new Matrix4f().translation(eye).scale(scale).translate(new Vector3f(eye).negate());
	}

	/** The placed block's own model, lit like the block; each quad goes where the held model's matching face is. */
	private static void submitBlockModel(BlockMorph.Target target, Matrix4fc modelInWorld, Vector3f offset, SubmitNodeCollector collector, Vec3 camera,
		ClientLevel level) {
		Matrix4f blockToModel = new Matrix4f(target.modelToBlock()).invert();
		Matrix4fc local = new Matrix4f().translation(new Vector3f(offset).negate()).mul(modelInWorld).mul(blockToModel);
		TempBlockRenderer.submit(target.pos(), target.state(), quad -> local, collector, camera, level);
	}

	/** The held model, for blocks it only fits into (a slab made double): lit by the brightest cell around the block. */
	private static void submitItemModel(MorphFlight flight, Matrix4fc pose, SubmitNodeCollector collector, ClientLevel level) {
		PoseStack poseStack = new PoseStack();
		poseStack.mulPose(pose);
		flight.model.submit(poseStack, collector, lightAround(level, flight.target.pos()), OverlayTexture.NO_OVERLAY, 0);
	}

	private static int lightAround(ClientLevel level, BlockPos pos) {
		int light = 0;
		for (Direction direction : Direction.values()) {
			BlockPos next = pos.relative(direction);
			light = LightCoordsUtil.max(light, LightCoordsUtil.pack(level.getBrightness(LightLayer.BLOCK, next), level.getBrightness(LightLayer.SKY, next)));
		}
		return light;
	}

	private static Vector3f offsetFromCamera(BlockPos pos, Vec3 camera) {
		return new Vector3f((float) (pos.getX() - camera.x), (float) (pos.getY() - camera.y), (float) (pos.getZ() - camera.z));
	}
}
