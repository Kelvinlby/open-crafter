package mod.kelvinlby.opencrafter.client.handview;

import com.mojang.blaze3d.vertex.PoseStack;
import mod.kelvinlby.opencrafter.client.handview.anim.Box;
import mod.kelvinlby.opencrafter.client.handview.anim.CubeRotation;
import mod.kelvinlby.opencrafter.mixin.handview.LayerRenderStateAccessor;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.item.ItemStackRenderState;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.VoxelShape;
import net.minecraft.world.entity.HumanoidArm;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Vector3f;
import org.jspecify.annotations.Nullable;

import java.util.List;

/**
 * Block placement: the held block item turns, moves and resizes until it is the placed block,
 * in place and in shape. Works for items drawn as block geometry; flat icons jab instead.
 */
final class BlockMorph {
	/**
	 * Where the held model ends up (its model space mapped into the placed block's cell), and its
	 * centre. {@code sameShape}: the model only turns into the block's own model, so the flight can
	 * be drawn with the block's model all the way.
	 */
	record Target(BlockPos pos, BlockState state, Matrix4f modelToBlock, Vector3f centre, boolean sameShape) {
	}

	private BlockMorph() {
	}

	/** The morph's end for this item and block, or null when the item cannot become the block. */
	static @Nullable Target resolve(ItemStackRenderState item, PlacedBlock placed, ClientLevel level) {
		if (!ModelFaces.isBlockModel(item)) {
			return null;
		}
		List<BakedQuad> itemQuads = ModelFaces.itemQuads(item);
		List<BakedQuad> blockQuads = ModelFaces.blockQuads(placed.state(), placed.pos());
		Box model = ModelFaces.bounds(itemQuads);
		Vector3f centre = model.centre();
		Matrix4f turn = CubeRotation.find(ModelFaces.faces(itemQuads), ModelFaces.faces(blockQuads));
		if (turn != null) {
			return new Target(placed.pos(), placed.state(), turn, centre, true);
		}
		Box added = Box.added(outline(placed.state(), level, placed.pos()), outline(placed.before(), level, placed.pos()));
		return added.isEmpty() ? null : new Target(placed.pos(), placed.state(), model.fitInto(added), centre, false);
	}

	/**
	 * A hand pose (before the item's display transform) in camera space as the world draws it, without
	 * view bobbing: the world pass adds the bobbing in its projection.
	 */
	static Matrix4f cameraPose(HandFrame frame, Matrix4fc handPose) {
		return frame.bob().invert().mul(HandSpace.fovCorrection().invert()).mul(frame.modelView()).mul(handPose);
	}

	/** Where vanilla holds an item by {@code arm}, in camera space; for a flight from an empty hand. */
	static Matrix4f restCameraPose(HandFrame frame, HumanoidArm arm) {
		return cameraPose(frame, frame.pose().translate(HandSpace.itemRest(arm)));
	}

	/** The held model's display transform (model space to the hand pose). */
	static Matrix4f displayTransform(ItemStackRenderState item) {
		List<LayerRenderStateAccessor> layers = ModelFaces.layers(item);
		PoseStack.Pose transform = new PoseStack.Pose();
		layers.getFirst().openCrafter$applyTransform(transform);
		return new Matrix4f(transform.pose());
	}

	private static Box outline(BlockState state, ClientLevel level, BlockPos pos) {
		VoxelShape shape = state.getShape(level, pos);
		if (shape.isEmpty()) {
			return new Box(new Vector3f(), new Vector3f());
		}
		AABB bounds = shape.bounds();
		return new Box(new Vector3f((float) bounds.minX, (float) bounds.minY, (float) bounds.minZ),
			new Vector3f((float) bounds.maxX, (float) bounds.maxY, (float) bounds.maxZ));
	}
}
