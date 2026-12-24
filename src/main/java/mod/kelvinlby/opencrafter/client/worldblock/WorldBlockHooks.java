package mod.kelvinlby.opencrafter.client.worldblock;

import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.world.level.block.state.BlockState;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Shared world-block hooks for modules that temporarily override meshed block states and submit
 * animated block models during {@code LevelRenderer.submitFeatures}.
 */
public final class WorldBlockHooks {
	@FunctionalInterface
	public interface MeshedStateOverride {
		BlockState meshedState(int x, int y, int z, BlockState state);
	}

	@FunctionalInterface
	public interface WorldSubmitter {
		void submitWorld(SubmitNodeCollector collector, CameraRenderState camera);
	}

	private static final List<MeshedStateOverride> MESH_OVERRIDES = new CopyOnWriteArrayList<>();
	private static final List<WorldSubmitter> WORLD_SUBMITTERS = new CopyOnWriteArrayList<>();

	private WorldBlockHooks() {
	}

	public static void registerMeshOverride(MeshedStateOverride override) {
		MESH_OVERRIDES.add(override);
	}

	public static void registerWorldSubmitter(WorldSubmitter submitter) {
		WORLD_SUBMITTERS.add(submitter);
	}

	/** What the chunk mesher draws at a position (safe to call from chunk meshing worker threads). */
	public static BlockState meshedState(int x, int y, int z, BlockState state) {
		BlockState result = state;
		for (MeshedStateOverride override : MESH_OVERRIDES) {
			result = override.meshedState(x, y, z, result);
		}
		return result;
	}

	/** Inside the level's feature submission: draws all temporary world block models. */
	public static void submitWorld(SubmitNodeCollector collector, CameraRenderState camera) {
		for (WorldSubmitter submitter : WORLD_SUBMITTERS) {
			submitter.submitWorld(collector, camera);
		}
	}
}
