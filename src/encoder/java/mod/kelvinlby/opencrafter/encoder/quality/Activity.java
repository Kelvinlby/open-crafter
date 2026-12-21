package mod.kelvinlby.opencrafter.encoder.quality;

import mod.kelvinlby.opencrafter.encoder.format.Phase;
import mod.kelvinlby.opencrafter.encoder.format.Rec;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/** One-second summaries on the connection clock. Only processed 26.3 PLAY packets count. */
final class Activity {
	static final long SECOND = 1_000_000;

	static final class Sample {
		double x, y, z, path, turn;
		int keys, ticks, actions, kinds, corrections;
		boolean positioned;

		double distance(Sample other) {
			double dx = x - other.x, dy = y - other.y, dz = z - other.z;
			return Math.sqrt(dx * dx + dy * dy + dz * dz);
		}

		boolean quiet() {
			return path < 0.08 && turn < 1 && keys == 0 && actions == 0;
		}
	}

	final List<Sample> samples = new ArrayList<>();
	long loaded = -1;
	long death = -1;
	boolean terrain, joined, gap;
	private transient boolean rotated;
	private transient double yaw, pitch;
	private transient int keys;

	void accept(Rec packet) {
		if (packet.gap()) {
			gap = true;
			return;
		}
		if (packet.phase() != Phase.PLAY) {
			return;
		}
		long time = packet.timeMicros();
		int id = packet.packetId();
		if (!packet.c2s()) {
			switch (id) {
				case 46 -> terrain = true; // chunk data
				case 50 -> joined = true; // login
				case 69 -> death = time; // combat kill
				case 73 -> {
					if (loaded >= 0) {
						at(time).corrections++;
					}
				}
				case 106 -> {
					if (ByteBuffer.wrap(packet.data()).getFloat(1) <= 0 && death < 0) {
						death = time;
					}
				}
			}
			return;
		}
		if (id == 44 && loaded < 0) {
			loaded = time;
		}
		if (loaded < 0 || death >= 0) {
			return;
		}
		Sample s = at(time);
		// Protocol 777. These IDs fit in a single byte, including for translated clients.
		switch (id) {
			case 13 -> s.ticks++;
			case 30, 31, 32, 34 -> motion(s, id, ByteBuffer.wrap(packet.data(), 1, packet.data().length - 1));
			case 43 -> {
				int input = packet.data()[1] & 127;
				if (keys != input) {
					s.keys++;
					keys = input;
				}
			}
			case 1, 3, 17, 18, 19, 24, 26, 36, 37, 39, 41, 46, 49, 52, 53, 54, 62, 66, 67 -> {
				s.actions++;
				s.kinds |= switch (id) {
					case 1 -> 1; // attack
					case 26 -> 2; // interact
					case 41 -> 4; // dig / drop / swap
					case 46 -> 8; // punch
					case 54 -> 16; // hotbar
					case 66 -> 32; // place
					case 67 -> 64; // use
					default -> 128; // menus, crafting, etc.
				};
			}
		}
	}

	private Sample at(long time) {
		long index = (time - loaded) / SECOND;
		if (index < 0 || index > 7 * 86400) {
			throw new IllegalArgumentException("Implausible recording clock");
		}
		while (samples.size() <= index) {
			Sample next = new Sample();
			if (!samples.isEmpty()) {
				Sample current = samples.getLast();
				next.x = current.x;
				next.y = current.y;
				next.z = current.z;
				next.positioned = current.positioned;
			}
			samples.add(next);
		}
		return samples.getLast();
	}

	private void motion(Sample s, int id, ByteBuffer body) {
		if (id != 32) {
			double x = body.getDouble(), y = body.getDouble(), z = body.getDouble();
			if (!Double.isFinite(x + y + z)) {
				throw new IllegalArgumentException("Invalid position");
			}
			if (s.positioned) {
				double dx = x - s.x, dy = y - s.y, dz = z - s.z;
				s.path += Math.sqrt(dx * dx + dy * dy + dz * dz);
			}
			s.positioned = true;
			s.x = x;
			s.y = y;
			s.z = z;
		}
		if (id != 30) {
			double a = body.getFloat(), b = body.getFloat();
			if (!Double.isFinite(a + b)) {
				throw new IllegalArgumentException("Invalid rotation");
			}
			if (rotated) {
				s.turn += Math.abs(Math.IEEEremainder(a - yaw, 360)) + Math.abs(b - pitch);
			}
			rotated = true;
			yaw = a;
			pitch = b;
		}
	}

	String problem() {
		if (gap) return "packet_gap";
		if (!joined || !terrain || loaded < 0) return "world_not_loaded";
		if (death >= 0 && death <= loaded) return "joined_dead";
		return null;
	}

	long playableEnd(long end) {
		long until = death < 0 ? end : Math.min(death, end);
		if (until > loaded) {
			at(until - 1);
		}
		return until;
	}
}
