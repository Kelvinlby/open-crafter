package mod.kelvinlby.opencrafter.client.fullbright;

import mod.kelvinlby.opencrafter.core.config.FullBrightConfig.LightType;
import net.minecraft.client.Minecraft;
import net.minecraft.util.LightCoordsUtil;

/**
 * A minimum block or sky light for blocks and entities (Full Bright's Luminance). Chunk meshes bake the light in, so
 * they are rebuilt whenever the minimum changes. Set on the client thread, read on chunk-compile threads too.
 */
final class MinimumLight {
	private volatile int block;
	private volatile int sky;

	/** Raises {@code type} to {@code level} and the other light to none. */
	void set(LightType type, int level) {
		apply(type == LightType.BLOCK ? level : 0, type == LightType.SKY ? level : 0);
	}

	void clear() {
		apply(0, 0);
	}

	int block() {
		return block;
	}

	int sky() {
		return sky;
	}

	/** Packed light coords raised to the minimum levels. */
	int raise(int packed) {
		int minBlock = block;
		int minSky = sky;
		if (minBlock == 0 && minSky == 0) {
			return packed;
		}
		return LightCoordsUtil.pack(Math.max(LightCoordsUtil.block(packed), minBlock), Math.max(LightCoordsUtil.sky(packed), minSky));
	}

	private void apply(int newBlock, int newSky) {
		if (newBlock == block && newSky == sky) {
			return;
		}
		block = newBlock;
		sky = newSky;
		rebuildChunks();
	}

	private static void rebuildChunks() {
		Minecraft minecraft = Minecraft.getInstance();
		if (minecraft.level != null) {
			minecraft.levelExtractor.allChanged();
		}
	}
}
