package mod.kelvinlby.opencrafter.encoder.client;

import com.mojang.blaze3d.platform.Window;
import com.mojang.blaze3d.systems.RenderSystem;
import mod.kelvinlby.opencrafter.encoder.EncoderLog;
import mod.kelvinlby.opencrafter.encoder.pipeline.EncodeConfig;
import mod.kelvinlby.opencrafter.encoder.pipeline.RenderDevice;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Options;
import net.minecraft.sounds.SoundSource;

import java.io.IOException;

/**
 * Settings a worker needs whatever the copied profile says. Only things that do not change the
 * picture (frame pacing, focus, sound) plus the capture size; never saved back to {@code options.txt}.
 */
final class WorkerOptions {
	private static final int UNLIMITED_FPS = 260;

	private WorkerOptions() {
	}

	static void apply(Minecraft minecraft, EncodeConfig config) throws IOException {
		var device = RenderSystem.getDevice().getDeviceInfo();
		EncoderLog.LOGGER.info("Worker using {} on {} ({})", device.backendName(), device.name(), device.type());
		if (!config.backend.equals("profile") && !device.backendName().equalsIgnoreCase(config.backend)) {
			throw new IOException("Requested " + config.backend + " but Minecraft selected " + device.backendName());
		}
		RenderDevice.resolve(config.gpu).verify(device.name(), device.type().name());
		Options options = minecraft.options;
		options.enableVsync().set(false);
		options.framerateLimit().set(UNLIMITED_FPS);
		options.pauseOnLostFocus = false;
		options.getSoundSourceOptionInstance(SoundSource.MASTER).set(0.0);
		ensureWindowSize(minecraft.getWindow(), config);
	}

	private static void ensureWindowSize(Window window, EncodeConfig config) {
		if (window.getWidth() != config.width || window.getHeight() != config.height) {
			throw new ReplayException("Framebuffer is " + window.getWidth() + "x" + window.getHeight()
				+ ", expected " + config.width + "x" + config.height, null);
		}
	}
}
