package mod.kelvinlby.opencrafter.client.config;

import dev.isxander.yacl3.api.ConfigCategory;
import dev.isxander.yacl3.api.Option;
import dev.isxander.yacl3.api.OptionGroup;
import mod.kelvinlby.opencrafter.core.config.CustomFovConfig;
import mod.kelvinlby.opencrafter.core.config.FullBrightConfig;
import mod.kelvinlby.opencrafter.core.config.FullBrightConfig.BrightnessMode;

import java.util.function.Consumer;
import java.util.function.Supplier;

/** How the world is drawn: a fixed field of view and full bright. */
final class RenderTab {
	private static final CustomFovConfig FOV_DEFAULTS = new CustomFovConfig();
	private static final FullBrightConfig BRIGHT_DEFAULTS = new FullBrightConfig();

	private RenderTab() {
	}

	static ConfigCategory build(CustomFovConfig fov, FullBrightConfig bright) {
		return ConfigCategory.createBuilder()
			.name(Texts.name("render"))
			.tooltip(Texts.description("render"))
			.group(customFov(fov))
			.group(fullBright(bright))
			.build();
	}

	private static OptionGroup customFov(CustomFovConfig draft) {
		return OptionGroup.createBuilder()
			.name(Texts.name("render.custom_fov"))
			.description(Options.description("render.custom_fov"))
			.option(Options.bool("render.custom_fov.enabled", FOV_DEFAULTS.enabled, () -> draft.enabled, value -> draft.enabled = value))
			.option(Options.intSlider("render.custom_fov.fov", FOV_DEFAULTS.fov, CustomFovConfig.MIN_FOV, CustomFovConfig.MAX_FOV,
				() -> draft.fov, value -> draft.fov = value))
			.option(Options.bool("render.custom_fov.hand_fix", FOV_DEFAULTS.handFix, () -> draft.handFix, value -> draft.handFix = value))
			.build();
	}

	private static OptionGroup fullBright(FullBrightConfig draft) {
		return OptionGroup.createBuilder()
			.name(Texts.name("render.full_bright"))
			.description(Options.description("render.full_bright"))
			.option(Options.bool("render.full_bright.enabled", BRIGHT_DEFAULTS.enabled, () -> draft.enabled, value -> draft.enabled = value))
			.option(mode("render.full_bright.overworld_mode", BRIGHT_DEFAULTS.overworldMode, () -> draft.overworldMode, value -> draft.overworldMode = value))
			.option(mode("render.full_bright.nether_mode", BRIGHT_DEFAULTS.netherMode, () -> draft.netherMode, value -> draft.netherMode = value))
			.option(mode("render.full_bright.end_mode", BRIGHT_DEFAULTS.endMode, () -> draft.endMode, value -> draft.endMode = value))
			.option(Options.choice("render.full_bright.light_type", FullBrightConfig.LightType.class, BRIGHT_DEFAULTS.lightType,
				() -> draft.lightType, value -> draft.lightType = value))
			.option(Options.intSlider("render.full_bright.minimum_light_level", BRIGHT_DEFAULTS.minimumLightLevel,
				FullBrightConfig.MIN_LIGHT_LEVEL, FullBrightConfig.MAX_LIGHT_LEVEL,
				() -> draft.minimumLightLevel, value -> draft.minimumLightLevel = value))
			.build();
	}

	private static Option<BrightnessMode> mode(String path, BrightnessMode fallback, Supplier<BrightnessMode> getter, Consumer<BrightnessMode> setter) {
		return Options.choice(path, BrightnessMode.class, fallback, getter, setter);
	}
}
