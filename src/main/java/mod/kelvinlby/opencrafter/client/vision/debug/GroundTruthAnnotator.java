package mod.kelvinlby.opencrafter.client.vision.debug;

import mod.kelvinlby.opencrafter.api.frame.FrameAnnotator;
import mod.kelvinlby.opencrafter.api.frame.FrameAnnotators;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.joml.Vector4f;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Debug-only frame annotation ({@code -Dopencrafter.vision.groundTruth=true}) with world state
 * read from the game at the moment of capture, to check the depth and flow streams against:
 * the camera's view-projection (without view bobbing: turn bobbing off when using it), every
 * nearby entity's rendered position and body yaw, and the planar depth of a grid of pixel centers
 * found by ray casting the block shapes on the CPU ({@code null}: the ray hit nothing).
 */
public final class GroundTruthAnnotator implements FrameAnnotator {
	private static final int PROBES_X = 32;
	private static final int PROBES_Y = 18;
	private static final double PROBE_RANGE = 512.0;
	private static final double ENTITY_RANGE = 48.0;

	public static void registerIfRequested(FrameAnnotators annotators) {
		if (FabricLoader.getInstance().isDevelopmentEnvironment() && Boolean.getBoolean("opencrafter.vision.groundTruth")) {
			annotators.register(new GroundTruthAnnotator());
		}
	}

	@Override
	public String key() {
		return "ground_truth";
	}

	@Override
	public @Nullable Object annotate(long frameIndex, int width, int height) {
		Minecraft minecraft = Minecraft.getInstance();
		ClientLevel level = minecraft.level;
		Camera camera = minecraft.gameRenderer.mainCamera();
		if (level == null || !camera.isInitialized()) {
			return null;
		}
		float partialTick = minecraft.getDeltaTracker().getGameTimeDeltaPartialTick(false);
		Matrix4f viewProjection = camera.getViewRotationProjectionMatrix(new Matrix4f());
		Map<String, Object> truth = new LinkedHashMap<>();
		truth.put("partial_tick", partialTick);
		truth.put("camera_pos", vector(camera.position()));
		truth.put("view_proj", columns(viewProjection));
		truth.put("entities", entities(level, camera, partialTick));
		truth.put("depth_probes", depthProbes(level, camera, viewProjection.invert(new Matrix4f()), width, height));
		return truth;
	}

	private static List<Object> entities(ClientLevel level, Camera camera, float partialTick) {
		List<Object> entities = new ArrayList<>();
		for (Entity entity : level.entitiesForRendering()) {
			if (entity == camera.entity() || entity.position().distanceTo(camera.position()) > ENTITY_RANGE) {
				continue;
			}
			Map<String, Object> state = new LinkedHashMap<>();
			state.put("id", entity.getId());
			state.put("type", BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()).toString());
			state.put("pos", vector(entity.getPosition(partialTick)));
			state.put("body_yaw", entity.getPreciseBodyRotation(partialTick));
			entities.add(state);
		}
		return entities;
	}

	private static List<Object> depthProbes(ClientLevel level, Camera camera, Matrix4f inverseViewProjection, int width, int height) {
		Vec3 origin = camera.position();
		Vector3f forward = new Vector3f(camera.forwardVector());
		List<Object> probes = new ArrayList<>();
		for (int j = 0; j < PROBES_Y; j++) {
			for (int i = 0; i < PROBES_X; i++) {
				double px = Math.floor((i + 0.5) * width / PROBES_X) + 0.5;
				double py = Math.floor((j + 0.5) * height / PROBES_Y) + 0.5;
				Vec3 direction = rayDirection(inverseViewProjection, px, py, width, height, forward);
				Double depth = planarDepth(level, camera, origin, direction, forward);
				Map<String, Object> probe = new LinkedHashMap<>();
				probe.put("x", px);
				probe.put("y", py);
				probe.put("depth", depth);
				probes.add(probe);
			}
		}
		return probes;
	}

	/** World-space direction through the image point (px, py), y down from the top row. */
	private static Vec3 rayDirection(Matrix4f inverseViewProjection, double px, double py, int width, int height, Vector3f forward) {
		float ndcX = (float) (px / width * 2.0 - 1.0);
		float ndcY = (float) (1.0 - py / height * 2.0);
		Vector4f near = inverseViewProjection.transform(new Vector4f(ndcX, ndcY, 0.25F, 1.0F));
		Vector4f far = inverseViewProjection.transform(new Vector4f(ndcX, ndcY, 0.75F, 1.0F));
		Vec3 a = new Vec3(near.x / near.w, near.y / near.w, near.z / near.w);
		Vec3 b = new Vec3(far.x / far.w, far.y / far.w, far.z / far.w);
		Vec3 direction = b.subtract(a).normalize();
		// Reversed or standard depth: make the direction point away from the camera
		return direction.dot(new Vec3(forward)) < 0 ? direction.scale(-1) : direction;
	}

	private static @Nullable Double planarDepth(ClientLevel level, Camera camera, Vec3 origin, Vec3 direction, Vector3f forward) {
		Vec3 end = origin.add(direction.scale(PROBE_RANGE));
		Entity viewer = camera.entity();
		ClipContext context = viewer == null
			? new ClipContext(origin, end, ClipContext.Block.VISUAL, ClipContext.Fluid.NONE, net.minecraft.world.phys.shapes.CollisionContext.empty())
			: new ClipContext(origin, end, ClipContext.Block.VISUAL, ClipContext.Fluid.NONE, viewer);
		BlockHitResult hit = level.clip(context);
		if (hit.getType() == HitResult.Type.MISS) {
			return null;
		}
		Vec3 offset = hit.getLocation().subtract(origin);
		return offset.x * forward.x() + offset.y * forward.y() + offset.z * forward.z();
	}

	private static List<Double> vector(Vec3 v) {
		return List.of(v.x, v.y, v.z);
	}

	private static List<Float> columns(Matrix4f matrix) {
		float[] values = matrix.get(new float[16]);
		List<Float> list = new ArrayList<>(16);
		for (float value : values) {
			list.add(value);
		}
		return list;
	}
}
