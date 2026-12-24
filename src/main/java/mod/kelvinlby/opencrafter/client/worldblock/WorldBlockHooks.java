package mod.kelvinlby.opencrafter.client.worldblock;

import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.world.level.block.state.BlockState;

import java.util.Arrays;
import java.util.Objects;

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

	private static final Object LOCK = new Object();
	private static volatile MeshedStateOverride[] overrides = new MeshedStateOverride[0];
	private static volatile WorldSubmitter[] submitters = new WorldSubmitter[0];

	private WorldBlockHooks() {
	}

	public static void registerMeshOverride(MeshedStateOverride override) {
		Objects.requireNonNull(override, "override");
		synchronized (LOCK) {
			MeshedStateOverride[] next = Arrays.copyOf(overrides, overrides.length + 1);
			next[next.length - 1] = override;
			overrides = next;
		}
	}

	public static void registerWorldSubmitter(WorldSubmitter submitter) {
		Objects.requireNonNull(submitter, "submitter");
		synchronized (LOCK) {
			WorldSubmitter[] next = Arrays.copyOf(submitters, submitters.length + 1);
			next[next.length - 1] = submitter;
			submitters = next;
		}
	}

	/** Package-private reset for unit tests. */
	static void resetForTest() {
		synchronized (LOCK) {
			overrides = new MeshedStateOverride[0];
			submitters = new WorldSubmitter[0];
		}
	}

	/** What the chunk mesher draws at a position (safe to call from chunk meshing worker threads). */
	public static BlockState meshedState(int x, int y, int z, BlockState state) {
		MeshedStateOverride[] current = overrides;
		BlockState result = state;
		for (int i = 0; i < current.length; i++) {
			result = current[i].meshedState(x, y, z, result);
		}
		return result;
	}

	/** Inside the level's feature submission: draws all temporary world block models. */
	public static void submitWorld(SubmitNodeCollector collector, CameraRenderState camera) {
		WorldSubmitter[] current = submitters;
		for (int i = 0; i < current.length; i++) {
			current[i].submitWorld(collector, camera);
		}
	}
}
