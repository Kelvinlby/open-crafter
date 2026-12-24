package mod.kelvinlby.opencrafter.transport.shm;

import mod.kelvinlby.opencrafter.api.frame.StreamSpec;

import java.lang.invoke.VarHandle;
import java.util.List;

import static mod.kelvinlby.opencrafter.transport.shm.RingLayout.*;

/** Writes the ring header, slot headers and stream tables into a {@link RingMapping}. */
final class RingHeaderWriter {
	private RingHeaderWriter() {
	}

	static void writeLayout(RingMapping target, int slotCount) {
		target.putInt(H_SLOT_COUNT, slotCount);
		target.putInt(H_MAX_STREAMS, MAX_STREAMS);
		target.putLong(H_SLOT_SIZE, target.slotSize);
		target.putLong(H_SLOTS_OFFSET, target.slotsOffset);
		target.putLong(H_LATEST, 0);
		target.putLong(H_WRITER_PID, ProcessHandle.current().pid());
		target.putInt(H_SLOT_HEADER_SIZE, SLOT_HEADER_SIZE);
		target.putInt(H_META_CAPACITY, META_CAPACITY);
		for (int slot = 0; slot < slotCount; slot++) {
			clearSlotHeader(target, target.slotBase(slot));
		}
	}

	/** Magic and version go last, so a reader never sees a half-initialised file as valid. */
	static void writeIdentity(RingMapping target) {
		target.putInt(H_VERSION, VERSION);
		VarHandle.storeStoreFence();
		target.putInt(H_MAGIC, MAGIC);
	}

	static void writeStreamTable(RingMapping target, long base, SlotPlan plan) {
		List<StreamSpec> streams = plan.streams();
		for (int i = 0; i < streams.size(); i++) {
			writeStreamEntry(target, base + streamEntry(i), streams.get(i), plan.offsets()[i]);
		}
		target.putInt(base + S_STREAM_COUNT, streams.size());
	}

	static void writeCommitFields(RingMapping target, long base, long frameIndex, long captureNanos, long sequence) {
		target.putLong(base + S_FRAME_INDEX, frameIndex);
		target.putLong(base + S_CAPTURE_NANOS, captureNanos);
		target.putLong(base + S_COMMIT, sequence);
	}

	private static void clearSlotHeader(RingMapping target, long base) {
		target.putLong(base + S_SEQ, 0);
		target.putLong(base + S_FRAME_INDEX, 0);
		target.putLong(base + S_CAPTURE_NANOS, 0);
		target.putLong(base + S_COMMIT, 0);
		target.putInt(base + S_STREAM_COUNT, 0);
		target.putInt(base + S_META_SIZE, 0);
	}

	private static void writeStreamEntry(RingMapping target, long entry, StreamSpec spec, long offset) {
		target.putPadded(entry + E_NAME, SlotPlan.nameBytes(spec), NAME_BYTES);
		target.putPadded(entry + E_DTYPE, SlotPlan.dtypeBytes(spec), DTYPE_BYTES);
		target.putInt(entry + E_CHANNELS, spec.channels());
		target.putInt(entry + E_WIDTH, spec.width());
		target.putInt(entry + E_HEIGHT, spec.height());
		target.putLong(entry + E_OFFSET, offset);
		target.putLong(entry + E_SIZE, spec.byteSize());
	}
}
