package mod.kelvinlby.opencrafter.core.config;

/** A fixed field of view in place of the game's own (which sprinting, effects and fluids change). Purely visual. */
public final class CustomFovConfig {
	public static final int MIN_FOV = 1;
	public static final int MAX_FOV = 179;

	public boolean enabled = false;
	/** Field of view of the world, in degrees. */
	public int fov = 70;
	/** Hands, held items and the fire overlay keep vanilla's field of view instead of {@link #fov}. */
	public boolean handFix = true;
}
