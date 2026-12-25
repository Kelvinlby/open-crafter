package mod.kelvinlby.opencrafter.encoder.cut;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;
import mod.kelvinlby.opencrafter.encoder.format.RecordingClip;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Remembers which recordings were already split, on disk, before their originals are deleted. The
 * manifest and labels are only rewritten at the end of a run: after a crash the next run takes the
 * finished recordings from here.
 */
final class CutJournal implements Closeable {
	private static final Gson JSON = new GsonBuilder().disableHtmlEscaping().create();

	private final Path file;
	private final Map<Path, Entry> finished = new LinkedHashMap<>();
	private final FileChannel out;

	/** One finished recording. */
	record Entry(String source, long originalBytes, long newBytes, List<Clip> clips) {
	}

	record Clip(RecordingClip originalClip, RecordingClip newClip, long timeShiftMicros, double tps, long outputBytes) {
	}

	private CutJournal(Path file) throws IOException {
		this.file = file;
		long valid = Files.exists(file) ? load() : 0;
		this.out = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
		out.truncate(valid);
		out.position(valid);
	}

	static CutJournal open(Path manifest) throws IOException {
		return new CutJournal(manifest.resolveSibling("." + manifest.getFileName() + ".cut-journal"));
	}

	/** Reads the complete lines; returns their length, so a line torn by the crash is overwritten. */
	private long load() throws IOException {
		byte[] bytes = Files.readAllBytes(file);
		int start = 0;
		for (int i = 0; i < bytes.length; i++) {
			if (bytes[i] != '\n') {
				continue;
			}
			String line = new String(bytes, start, i - start, StandardCharsets.UTF_8);
			try {
				Entry entry = JSON.fromJson(line, Entry.class);
				finished.put(Path.of(entry.source()), entry);
			} catch (JsonParseException e) {
				throw new CutException("Unreadable cut journal " + file + ": " + line, e);
			}
			start = i + 1;
		}
		return start;
	}

	/** The result of an earlier interrupted run, or null if this recording still has to be cut. */
	synchronized ClipCutter.RecordingCutResult finished(Path source, List<RecordingClip> clips) throws IOException {
		Entry entry = finished.get(source);
		if (entry == null) {
			return null;
		}
		if (!entry.clips().stream().map(Clip::originalClip).toList().equals(clips)) {
			throw new CutException("The interrupted run cut other clips from " + source + "; see " + file);
		}
		for (Clip clip : entry.clips()) {
			Path output = Path.of(clip.newClip().source());
			if (!Files.isRegularFile(output) || Files.size(output) != clip.outputBytes()) {
				throw new CutException("Clip file of the interrupted run is missing or changed: " + output);
			}
		}
		return new ClipCutter.RecordingCutResult(source, entry.originalBytes(), entry.newBytes(), false, List.of(),
			entry.clips().stream().map(c -> new ClipCutter.CutClipResult(c.originalClip(), c.newClip(),
				Path.of(c.newClip().source()), c.timeShiftMicros(), c.tps(), c.outputBytes())).toList());
	}

	/** Returns once the entry is on disk; only then may the original be deleted. */
	synchronized void record(ClipCutter.RecordingCutResult result) throws IOException {
		Entry entry = new Entry(result.originalSource().toString(), result.originalBytes(), result.newBytes(),
			result.clips().stream().map(c -> new Clip(c.originalClip(), c.newClip(), c.timeShiftMicros(), c.tps(),
				c.outputBytes())).toList());
		ByteBuffer line = ByteBuffer.wrap((JSON.toJson(entry) + "\n").getBytes(StandardCharsets.UTF_8));
		while (line.hasRemaining()) {
			out.write(line);
		}
		out.force(true);
	}

	/** The manifest and labels are rewritten: nothing is left to recover. */
	void discard() throws IOException {
		close();
		Files.deleteIfExists(file);
	}

	@Override
	public void close() throws IOException {
		out.close();
	}
}
