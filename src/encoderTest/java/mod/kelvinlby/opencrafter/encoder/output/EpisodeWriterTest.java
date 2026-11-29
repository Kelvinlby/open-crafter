package mod.kelvinlby.opencrafter.encoder.output;

import mod.kelvinlby.opencrafter.encoder.pipeline.EncodeConfig;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Writes every array stream through the episode writer into {@code episode/}, with the default
 * settings, plus the raw scene-flow frames; the Python reader's test decodes them and compares
 * with those and the reference frames in {@code streams/} (written by {@link ArrayStreamWriterTest}).
 */
class EpisodeWriterTest {
	private static final int WIDTH = 37;
	private static final int HEIGHT = 11;
	private static final int FRAMES = 3;

	@Test
	void writesOneFilePerArrayStream() throws IOException {
		Path dir = Path.of("episode");
		EncodeConfig config = new EncodeConfig();
		config.width = WIDTH;
		config.height = HEIGHT;
		config.streams = List.of("optical_flow", "scene_flow", "depth", "flow_occluded");
		try (EpisodeWriter writer = new EpisodeWriter(dir, config)) {
			for (int f = 0; f < FRAMES; f++) {
				writer.submit(new EpisodeWriter.Frame(f, frameStreams(writer, f), Map.of("index", f)));
			}
		}
		for (String stream : config.streams) {
			assertTrue(Files.size(dir.resolve(stream + ".ocs")) > 0, stream);
		}
		assertTrue(Files.exists(dir.resolve("frames.jsonl.zst")));
		for (int f = 0; f < FRAMES; f++) {
			ByteBuffer scene = sceneFlowFrame(f);
			byte[] bytes = new byte[scene.remaining()];
			scene.get(bytes);
			Files.write(dir.resolve("scene_flow-" + f + ".f32"), bytes);
		}
	}

	private static Map<String, ByteBuffer> frameStreams(EpisodeWriter writer, int frame) {
		Map<String, ByteBuffer> streams = new LinkedHashMap<>();
		streams.put("optical_flow", copy(writer, "optical_flow", ArrayStreamWriterTest.flowFrame(frame)));
		streams.put("scene_flow", copy(writer, "scene_flow", sceneFlowFrame(frame)));
		streams.put("depth", copy(writer, "depth", ArrayStreamWriterTest.depthFrame(frame)));
		streams.put("flow_occluded", copy(writer, "flow_occluded", ArrayStreamWriterTest.maskFrame(frame)));
		assertEquals(WIDTH * HEIGHT * 4, streams.get("depth").remaining());
		return streams;
	}

	private static ByteBuffer copy(EpisodeWriter writer, String stream, ByteBuffer frame) {
		return writer.borrow(stream, frame.remaining()).put(frame).flip();
	}

	/** The optical-flow frame with a third channel that is 0 (still terrain) in the left half. */
	static ByteBuffer sceneFlowFrame(int frame) {
		ByteBuffer flow = ArrayStreamWriterTest.flowFrame(frame);
		ByteBuffer buffer = ByteBuffer.allocate(WIDTH * HEIGHT * 3 * 4).order(flow.order());
		for (int i = 0; i < WIDTH * HEIGHT; i++) {
			boolean still = i % WIDTH < WIDTH / 2;
			buffer.putFloat(still ? 0 : flow.getFloat(i * 8) / 16)
				.putFloat(still ? 0 : flow.getFloat(i * 8 + 4) / 16)
				.putFloat(still ? 0 : (float) Math.sin(i * 0.1));
		}
		return buffer.flip();
	}
}
