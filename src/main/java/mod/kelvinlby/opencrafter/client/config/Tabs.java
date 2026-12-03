package mod.kelvinlby.opencrafter.client.config;

import dev.isxander.yacl3.api.ConfigCategory;
import dev.isxander.yacl3.api.OptionGroup;

import java.util.List;

/** Builds a tab from the option groups of the sections it gathers. */
final class Tabs {
	private Tabs() {
	}

	static ConfigCategory of(String path, List<OptionGroup> groups) {
		return ConfigCategory.createBuilder()
			.name(Texts.name(path))
			.tooltip(Texts.description(path))
			.groups(groups)
			.build();
	}

	static OptionGroup.Builder group(String path) {
		return OptionGroup.createBuilder().name(Texts.name(path)).description(Options.description(path));
	}
}
