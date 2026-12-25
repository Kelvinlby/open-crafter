package mod.kelvinlby.opencrafter.core.config;

import mod.kelvinlby.opencrafter.core.config.handview.HandViewConfig;

/** Root of the persisted configuration; one section per module. */
public final class OpenCrafterConfig {
	public TransportConfig transport = new TransportConfig();
	public VisionConfig vision = new VisionConfig();
	public InputConfig input = new InputConfig();
	public HandViewConfig handView = new HandViewConfig();
	public InventoryViewConfig inventoryView = new InventoryViewConfig();
	public InteractionConfig interaction = new InteractionConfig();
	public GazeConfig gaze = new GazeConfig();
	public ContactEffectsConfig contactEffects = new ContactEffectsConfig();
	public CustomFovConfig customFov = new CustomFovConfig();
	public FullBrightConfig fullBright = new FullBrightConfig();
	public CrosshairConfig crosshair = new CrosshairConfig();

	/** Replaces any missing or null sections (e.g. from partial or hand-edited JSON) with defaults. */
	public void normalize() {
		if (transport == null) {
			transport = new TransportConfig();
		}
		transport.normalize();
		if (vision == null) {
			vision = new VisionConfig();
		}
		if (vision.rateMode == null) {
			vision.rateMode = VisionConfig.RateMode.FIXED_HZ;
		}
		if (input == null) {
			input = new InputConfig();
		}
		if (handView == null) {
			handView = new HandViewConfig();
		}
		handView.normalize();
		if (inventoryView == null) {
			inventoryView = new InventoryViewConfig();
		}
		if (interaction == null) {
			interaction = new InteractionConfig();
		}
		if (gaze == null) {
			gaze = new GazeConfig();
		}
		if (contactEffects == null) {
			contactEffects = new ContactEffectsConfig();
		}
		if (customFov == null) {
			customFov = new CustomFovConfig();
		}
		if (fullBright == null) {
			fullBright = new FullBrightConfig();
		}
		fullBright.normalize();
		if (crosshair == null) {
			crosshair = new CrosshairConfig();
		}
	}
}
