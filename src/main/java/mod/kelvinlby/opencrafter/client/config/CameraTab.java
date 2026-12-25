package mod.kelvinlby.opencrafter.client.config;

import dev.isxander.yacl3.api.ConfigCategory;
import mod.kelvinlby.opencrafter.core.config.OpenCrafterConfig;

import java.util.List;
import java.util.stream.Stream;

/** What the camera shows: where it looks (gaze), its field of view, the world's brightness and the crosshair. */
final class CameraTab {
	private CameraTab() {
	}

	static ConfigCategory build(OpenCrafterConfig draft) {
		return Tabs.of("camera", Stream.of(
			GazeSection.groups(draft.gaze),
			RenderSection.groups(draft.customFov, draft.fullBright, draft.crosshair)
		).flatMap(List::stream).toList());
	}
}
