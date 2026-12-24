package mod.kelvinlby.opencrafter.encoder.quality;

import mod.kelvinlby.opencrafter.encoder.config.LabelConfig;
import mod.kelvinlby.opencrafter.encoder.format.Phase;
import mod.kelvinlby.opencrafter.encoder.format.Rec;
import mod.kelvinlby.opencrafter.encoder.format.VarInts;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Sparse protocol 777 evidence on the connection clock. */
final class GameplayEvents {
	final List<Long> attack = new ArrayList<>();
	final List<Long> dealt = new ArrayList<>();
	final List<Long> received = new ArrayList<>();
	final List<Long> digging = new ArrayList<>();
	final List<Placement> placements = new ArrayList<>();

	record Placement(long use, long update) {}

	private final transient LabelConfig config;
	private transient int player = -1;
	private final transient Map<Long, Long> uses = new HashMap<>();

	GameplayEvents() {
		this(new LabelConfig());
	}

	GameplayEvents(LabelConfig config) {
		this.config = config;
	}

	void accept(Rec rec) {
		if (rec.gap()) throw new IllegalArgumentException("Packet gap");
		if (rec.phase() != Phase.PLAY) return;
		long time = rec.timeMicros();
		byte[] data = rec.data();
		if (rec.c2s()) {
			switch (rec.packetId()) {
				case 1 -> attack.add(time);
				case 41 -> {
					int action = data[1] & 255;
					if (action == 0 || action == 3) {
						boolean inWorld = true;
						if (data.length >= 10) {
							long packed = ByteBuffer.wrap(data).getLong(2);
							int y = (int) (packed & 0xFFF);
							if (y >= 2048) y -= 4096;
							inWorld = y >= config.minWorldY && y <= config.maxWorldY;
						}
						if (inWorld) digging.add(time);
					}
					if (action == 8) attack.add(time); // spear stab
				}
				case 66 -> {
					var in = ByteBuffer.wrap(data).position(1);
					VarInts.readVarInt(in); // hand
					uses.put(adjacent(in.getLong(), VarInts.readVarInt(in)), time);
				}
			}
		} else {
			switch (rec.packetId()) {
				case 8 -> {
					if (!uses.isEmpty()) blockUpdate(ByteBuffer.wrap(data).position(1), time);
				}
				case 25 -> damage(ByteBuffer.wrap(data).position(1), time);
				case 50 -> player = ByteBuffer.wrap(data).getInt(1);
			}
		}
	}

	private void blockUpdate(ByteBuffer in, long time) {
		Long use = uses.remove(in.getLong());
		// A non-air state at the clicked face supports placement but can also be a correction.
		if (use != null && time >= use && time - use <= config.placementConfirmMicros && VarInts.readVarInt(in) > 0) {
			placements.add(new Placement(use, time));
		}
	}

	private void damage(ByteBuffer in, long time) {
		int victim = VarInts.readVarInt(in);
		VarInts.readVarInt(in); // damage type
		int cause = VarInts.readVarInt(in) - 1;
		if (player < 0 || cause < 0 || victim == cause) return;
		if (cause == player) dealt.add(time);
		if (victim == player) received.add(time);
	}

	// Packed BlockPos uses 26 bits for X, 26 for Z and 12 for Y. Avoid carry between fields.
	static long adjacent(long pos, int face) {
		int shift = switch (face) {
			case 0, 1 -> 0;
			case 2, 3 -> 12;
			case 4, 5 -> 38;
			default -> throw new IllegalArgumentException("Invalid block face");
		};
		long mask = shift == 0 ? 4095 : 0x3ffffffL << shift;
		long delta = (face % 2 == 0 ? -1L : 1L) << shift;
		return (pos & ~mask) | ((pos + delta) & mask);
	}
}
