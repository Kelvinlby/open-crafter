package mod.kelvinlby.opencrafter.client.vision;

import mod.kelvinlby.opencrafter.api.ModContext;
import mod.kelvinlby.opencrafter.api.ModModule;
import mod.kelvinlby.opencrafter.api.frame.FramePublisher;
import mod.kelvinlby.opencrafter.client.vision.capture.VisionCapture;
import mod.kelvinlby.opencrafter.client.vision.debug.DebugDumpPublisher;
import mod.kelvinlby.opencrafter.client.vision.debug.DebugScenario;
import mod.kelvinlby.opencrafter.client.vision.debug.GroundTruthAnnotator;
import mod.kelvinlby.opencrafter.client.vision.flow.FlowRenderer;
import mod.kelvinlby.opencrafter.client.vision.gpu.VisionPipelines;
import mod.kelvinlby.opencrafter.client.vision.model.VisionSettings;
import mod.kelvinlby.opencrafter.client.vision.model.VisionStats;
import mod.kelvinlby.opencrafter.client.vision.model.VisionStream;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.loader.api.FabricLoader;
import org.jspecify.annotations.Nullable;

import java.util.Arrays;

/** Vision sensor: RGB, ground-truth optical flow, scene flow and depth of the final presented frame. */
public final class VisionModule implements ModModule, AutoCloseable {
	private @Nullable VisionControl control;
	private @Nullable VisionCapture capture;
	private @Nullable FlowRenderer flow;

	@Override
	public void install(ModContext context) {
		VisionPipelines.bootstrap();
		boolean devEnv = FabricLoader.getInstance().isDevelopmentEnvironment();
		VisionSettings settings = new VisionSettings(context.config());
		VisionStats stats = new VisionStats();
		FramePublisher publisher = devEnv ? DebugDumpPublisher.wrapIfRequested(context.frames()) : context.frames();
		flow = new FlowRenderer(VisionHooks.recorder());
		capture = new VisionCapture(settings, publisher, stats, flow, context.annotators());
		VisionHooks.install(capture, flow);
		ClientTickEvents.END_CLIENT_TICK.register(client -> {
			VisionCapture current = capture;
			if (current != null) {
				current.onClientTick();
			}
		});
		context.config().onReplace((old, edited) -> settings.useRate(edited.vision.rateMode, edited.vision.fixedHz));
		control = new VisionControl(settings, stats, publisher);
		applyStartupStreams(control);
		new VisionOps(control).register(context.handlers());
		if (devEnv) {
			DebugScenario.installIfRequested();
			GroundTruthAnnotator.registerIfRequested(context.annotators());
		}
	}

	/** The control surface, for the settings screen; available after {@link #install}. */
	public VisionControl control() {
		return control;
	}

	@Override
	public void close() {
		VisionHooks.uninstall();
		VisionCapture currentCapture = capture;
		FlowRenderer currentFlow = flow;
		capture = null;
		flow = null;
		try (currentFlow; currentCapture) {
			// Close capture (draining GPU readbacks) before releasing flow textures.
		}
	}

	/** {@code -Dopencrafter.vision.streams=rgb,optical_flow,...} sets the streams before any backend connects (testing aid). */
	private static void applyStartupStreams(VisionControl control) {
		String streams = System.getProperty("opencrafter.vision.streams");
		if (streams != null) {
			control.setStreams(Arrays.stream(streams.split(",")).map(String::strip).map(VisionStream::byWireName).toList());
		}
	}
}
