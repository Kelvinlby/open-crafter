package mod.kelvinlby.opencrafter.client.config;

import dev.isxander.yacl3.api.ConfigCategory;
import dev.isxander.yacl3.api.OptionGroup;
import mod.kelvinlby.opencrafter.client.vision.VisionControl;
import mod.kelvinlby.opencrafter.core.config.OpenCrafterConfig;
import mod.kelvinlby.opencrafter.transport.TransportModule;

import java.util.ArrayList;
import java.util.List;

/** Everything about backends: where they connect, the frames they get, the keys they hold; status last. */
final class ConnectionTab {
	private ConnectionTab() {
	}

	static ConfigCategory build(OpenCrafterConfig draft, TransportModule transport, VisionControl vision) {
		List<OptionGroup> groups = new ArrayList<>(TransportSection.groups(draft.transport, transport));
		groups.add(VisionSection.rate(draft.vision));
		groups.add(InputSection.holds(draft.input));
		groups.add(TransportSection.status(transport));
		groups.add(VisionSection.status(vision));
		return Tabs.of("connection", groups);
	}
}
