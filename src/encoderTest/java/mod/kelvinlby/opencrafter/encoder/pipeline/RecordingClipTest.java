package mod.kelvinlby.opencrafter.encoder.pipeline;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class RecordingClipTest {
	@Test
	void disjointRangesOfOneSourceBecomeSeparateEpisodes(@TempDir Path dir) throws IOException {
		Path manifest = dir.resolve("clips.jsonl");
		Files.writeString(manifest, """
			{"source":"a.mcrec","connection":"session","startMicros":10,"endMicros":50}
			{"source":"a.mcrec","connection":"session","startMicros":70,"endMicros":90}
			""");
		var inputs = RecordingScanner.inputs(List.of(manifest));
		assertEquals(2, inputs.size());
		assertNotEquals(inputs.getFirst().name(), inputs.getLast().name());
		assertEquals(dir.resolve("a.mcrec"), inputs.getFirst().path());
		var clip = inputs.getFirst().clip();
		assertFalse(clip.contains(9));
		assertTrue(clip.contains(10));
		assertFalse(clip.contains(50));
		Files.writeString(manifest, """
			{"source":"a.mcrec","connection":"session","startMicros":50,"endMicros":50}
			""");
		assertThrows(IOException.class, () -> RecordingScanner.inputs(List.of(manifest)));
	}
}
