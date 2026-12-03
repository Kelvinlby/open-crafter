package mod.kelvinlby.opencrafter.client.handview;

import com.mojang.blaze3d.vertex.PoseStack;
import mod.kelvinlby.opencrafter.client.handview.anim.PoseBlend;
import mod.kelvinlby.opencrafter.client.worldblock.TempBlockRenderer;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.LightCoordsUtil;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Vector3f;

/**
 * Draws a {@link MorphFlight} in the level's feature submission, so it is shaded, lit and hidden
 * behind nearer geometry like the world (shader packs included), and lands as exactly what the
 * chunk mesh then shows. Blends in camera space (as the world draws it, without view bobbing):
 * from where it left the hand to its block.
 */
final class FlightRenderer {
	private static final Matrix4fc IN_PLACE = new Matrix4f();

	private FlightRenderer() {
	}

	/**
	 * Submits a flight {@code weight} of the way to its block. {@code mustBeSeen}: nothing is drawn and
	 * false returned when its centre is out of view.
	 */
	static boolean submit(MorphFlight flight, float weight, boolean mustBeSeen, SubmitNodeCollector collector, Vec3 camera, ClientLevel level) {
		BlockMorph.Target target = flight.target;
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
		if (mustBeSeen && !HandSpace.onScreen(inCamera.transformPosition(new Vector3f(target.centre())))) {
			return false;
		}
		Matrix4f inWorld = new Matrix4f(view).invert().mul(inCamera);
		if (target.sameShape()) {
			submitBlockModel(target, inWorld, offset, collector, camera, level);
		} else {
			submitItemModel(flight, inWorld.mul(display.invert()), collector, level);
		}
		return true;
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
