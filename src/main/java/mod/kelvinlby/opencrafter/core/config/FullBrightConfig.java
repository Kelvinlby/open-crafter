package mod.kelvinlby.opencrafter.core.config;

/** Makes the world fully bright, with a mode per dimension. Purely visual: the server's light is unchanged. */
public final class FullBrightConfig {
	public static final int MIN_LIGHT_LEVEL = 0;
	public static final int MAX_LIGHT_LEVEL = 15;

	/** How the world is lit up. */
	public enum BrightnessMode {
		/** Every light level drawn as full light (the lightmap is white). */
		GAMMA,
		/** A client-side Night Vision effect on the player. */
		POTION,
		/** A minimum block or sky light for blocks and entities. */
		LUMINANCE
	}

	/** Which light Luminance raises. */
	public enum LightType {
		BLOCK,
		SKY
	}

	public boolean enabled = false;
	public BrightnessMode overworldMode = BrightnessMode.GAMMA;
	public BrightnessMode netherMode = BrightnessMode.GAMMA;
	public BrightnessMode endMode = BrightnessMode.GAMMA;
	/** The light Luminance raises. */
	public LightType lightType = LightType.BLOCK;
	/** The light level Luminance raises it to. */
	public int minimumLightLevel = 8;

	void normalize() {
		if (overworldMode == null) {
			overworldMode = BrightnessMode.GAMMA;
		}
		if (netherMode == null) {
			netherMode = BrightnessMode.GAMMA;
		}
		if (endMode == null) {
			endMode = BrightnessMode.GAMMA;
		}
		if (lightType == null) {
			lightType = LightType.BLOCK;
		}
	}
}
