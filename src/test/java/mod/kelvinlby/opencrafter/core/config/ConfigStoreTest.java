package mod.kelvinlby.opencrafter.core.config;

import mod.kelvinlby.opencrafter.core.config.handview.SwingConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConfigStoreTest {
	@TempDir
	Path dir;

	@Test
	void copiesAreIndependentOfTheStore() {
		ConfigStore store = ConfigStore.load(dir.resolve("c.json"));
		OpenCrafterConfig draft = store.copy();
		draft.handView.enabled = true;
		assertFalse(store.get().handView.enabled);
		assertNotSame(store.get().handView, draft.handView);
	}

	@Test
	void replacePersistsAndTellsListenersOldAndNew() throws Exception {
		Path file = dir.resolve("c.json");
		ConfigStore store = ConfigStore.load(file);
		List<String> seen = new ArrayList<>();
		store.onReplace((old, edited) -> seen.add(old.handView.swing.leftClick + "->" + edited.handView.swing.leftClick));
		OpenCrafterConfig draft = store.copy();
		draft.handView.swing.leftClick = SwingConfig.LeftClickAnimation.STUB;
		store.replace(draft);
		assertEquals(List.of("VANILLA->STUB"), seen);
		assertTrue(Files.readString(file).contains("\"STUB\""));
		assertEquals(SwingConfig.LeftClickAnimation.STUB, ConfigStore.load(file).get().handView.swing.leftClick);
	}

	@Test
	void oldFilesWithoutHandViewGetDefaults() throws Exception {
		Path file = dir.resolve("c.json");
		Files.writeString(file, "{\"vision\":{\"rateMode\":\"TICK\",\"fixedHz\":5.0}}");
		OpenCrafterConfig config = ConfigStore.load(file).get();
		assertEquals(VisionConfig.RateMode.TICK, config.vision.rateMode);
		assertFalse(config.handView.enabled);
		assertEquals(SwingConfig.VANILLA_SWING_TICKS, config.handView.swing.swingTicks);
	}

	@Test
	void transportComparisonSeesEveryField() {
		TransportConfig a = new TransportConfig();
		TransportConfig b = a.copy();
		assertTrue(a.sameAs(b));
		b.tcpPort = 1234;
		assertFalse(a.sameAs(b));
	}

	@Test
	void corruptJsonIsBackedUpAndReplacedWithDefaults() throws Exception {
		Path file = dir.resolve("broken.json");
		String corrupt = "{ not valid json !!!";
		Files.writeString(file, corrupt);

		ConfigStore store = ConfigStore.load(file);

		Path backup = dir.resolve("broken.json.corrupt");
		assertTrue(Files.exists(backup), "Corrupt config must be backed up");
		assertEquals(corrupt, Files.readString(backup));
		assertNotNull(store.get().vision);
		assertEquals(VisionConfig.RateMode.FIXED_HZ, store.get().vision.rateMode);
		// The repaired file itself should now reload cleanly.
		assertEquals(20.0, ConfigStore.load(file).get().vision.fixedHz);
	}

	@Test
	void explicitNullSectionsAreNormalizedToDefaults() throws Exception {
		Path file = dir.resolve("nulls.json");
		Files.writeString(file, """
			{
			  "transport": null,
			  "vision": null,
			  "input": null,
			  "handView": { "swing": null, "mainHand": { "scale": null }, "eating": null },
			  "inventoryView": null,
			  "interaction": null,
			  "gaze": null,
			  "contactEffects": null,
			  "customFov": null,
			  "fullBright": { "overworldMode": null }
			}
			""");

		OpenCrafterConfig config = ConfigStore.load(file).get();

		assertNotNull(config.transport);
		assertNotNull(config.transport.listen);
		assertNotNull(config.vision);
		assertNotNull(config.vision.rateMode);
		assertNotNull(config.input);
		assertNotNull(config.handView);
		assertNotNull(config.handView.swing);
		assertNotNull(config.handView.swing.leftClick);
		assertNotNull(config.handView.mainHand.scale);
		assertNotNull(config.handView.eating.offset);
		assertNotNull(config.inventoryView);
		assertNotNull(config.interaction);
		assertNotNull(config.gaze);
		assertNotNull(config.contactEffects);
		assertNotNull(config.customFov);
		assertNotNull(config.fullBright);
		assertNotNull(config.fullBright.overworldMode);
	}

	@Test
	void loadsAndSavesRelativePathWithNullParent() throws Exception {
		Path relative = Path.of("opencrafter-test-null-parent-" + System.nanoTime() + ".json");
		assertEquals(null, relative.getParent());
		try {
			ConfigStore store = ConfigStore.load(relative);
			assertTrue(Files.exists(relative));
			assertEquals(20.0, store.get().vision.fixedHz);
		} finally {
			Files.deleteIfExists(relative);
			Files.deleteIfExists(Path.of(relative + ".tmp"));
		}
	}

	@Test
	void replaceDoesNotMutateCurrentWhenSaveFails() throws Exception {
		Path file = dir.resolve("c.json");
		ConfigStore store = ConfigStore.load(file);
		OpenCrafterConfig before = store.get();
		List<String> events = new ArrayList<>();
		store.onReplace((old, edited) -> events.add("called"));

		// A directory at the .tmp path forces Files.newBufferedWriter to fail with IOException.
		Files.createDirectory(dir.resolve("c.json.tmp"));

		OpenCrafterConfig draft = store.copy();
		draft.handView.enabled = true;
		assertThrows(IllegalStateException.class, () -> store.replace(draft));

		assertSame(before, store.get());
		assertFalse(store.get().handView.enabled);
		assertTrue(events.isEmpty());
	}

	@Test
	void throwingReplaceListenerDoesNotAbortSubsequentListeners() {
		Path file = dir.resolve("c.json");
		ConfigStore store = ConfigStore.load(file);
		List<String> seen = new ArrayList<>();
		store.onReplace((old, edited) -> seen.add("first:" + edited.handView.enabled));
		store.onReplace((old, edited) -> {
			throw new RuntimeException("boom");
		});
		store.onReplace((old, edited) -> seen.add("third:" + old.handView.enabled + "->" + edited.handView.enabled));

		OpenCrafterConfig draft = store.copy();
		draft.handView.enabled = true;
		store.replace(draft);

		assertTrue(store.get().handView.enabled);
		assertEquals(List.of("first:true", "third:false->true"), seen);
	}
}
