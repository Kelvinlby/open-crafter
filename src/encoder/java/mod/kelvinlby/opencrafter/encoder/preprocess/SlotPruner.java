package mod.kelvinlby.opencrafter.encoder.preprocess;

import mod.kelvinlby.opencrafter.encoder.EncoderLog;
import mod.kelvinlby.opencrafter.encoder.format.Phase;
import mod.kelvinlby.opencrafter.encoder.format.Rec;
import mod.kelvinlby.opencrafter.encoder.format.Recording;
import mod.kelvinlby.opencrafter.encoder.format.RecordingReader;
import mod.kelvinlby.opencrafter.encoder.format.VarInts;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketType;
import net.minecraft.network.protocol.game.GamePacketTypes;
import net.minecraft.network.protocol.game.GameProtocols;
import net.minecraft.network.protocol.game.ServerboundSetCarriedItemPacket;
import net.minecraft.world.entity.EntityEvent;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Discards idle hotbar slot switches: if the player switches to a slot and performs zero main-hand
 * actions (swinging at air does not count) and no totem pop before switching away, that switch is
 * dropped, and any now-redundant switch back to the already-held slot is also dropped.
 *
 * <p>Split into an offline full-recording pre-pass ({@link #analyze(Recording, int, int)}) that
 * builds a {@link SlotDwellPlan}, and an online {@link Pass} that applies the plan during replay.
 */
public final class SlotPruner {
	private static final int DEFAULT_MIN_WORLD_Y = -64;
	private static final int DEFAULT_MAX_WORLD_Y = 320;
	private static final int ACTION_START_DESTROY = 0;
	private static final int ACTION_CHANGE_DESTROY_DIR = 1;
	private static final int ACTION_ABORT_DESTROY = 2;
	private static final int ACTION_STOP_DESTROY = 3;
	private static final int ACTION_DROP_ALL = 4;
	private static final int ACTION_DROP_ITEM = 5;
	private static final int ACTION_RELEASE_USE = 6;
	private static final int ACTION_SWAP_OFFHAND = 7;
	private static final int ACTION_STAB = 8;

	private SlotPruner() {
	}

	/** Scans a native-protocol recording once before replay starts using default world Y bounds. */
	public static SlotDwellPlan analyze(Recording recording) throws IOException {
		return analyze(recording, DEFAULT_MIN_WORLD_Y, DEFAULT_MAX_WORLD_Y);
	}

	/** Scans a native-protocol recording once before replay starts to build the keep/drop plan. */
	public static SlotDwellPlan analyze(Recording recording, int minWorldY, int maxWorldY) throws IOException {
		Ids ids = Ids.resolve();
		SlotDwellPlan.Builder builder = new SlotDwellPlan.Builder();
		boolean loaded = false;
		int localPlayerId = Integer.MIN_VALUE;
		boolean usingMainHand = false;

		try (RecordingReader reader = recording.reader()) {
			Rec rec;
			while ((rec = reader.next()) != null) {
				if (rec.gap() || rec.phase() != Phase.PLAY) {
					continue;
				}
				byte[] data = rec.data();
				if (data.length == 0) {
					continue;
				}
				VarInts.Decoded pid = VarInts.readVarInt(data, 0);
				if (pid == null) {
					continue;
				}
				int id = pid.value();
				int body = pid.nextOffset();

				if (!rec.c2s()) {
					if (id == ids.s2cLogin && data.length >= body + 4) {
						localPlayerId = readInt(data, body);
						usingMainHand = false;
						builder.onServerHeldSlot(-1);
					} else if (id == ids.s2cRespawn) {
						usingMainHand = false;
						builder.onServerHeldSlot(-1);
					} else if (id == ids.s2cSetHeldSlot) {
						VarInts.Decoded slot = VarInts.readVarInt(data, body);
						if (slot != null) {
							usingMainHand = false;
							builder.onServerHeldSlot(slot.value());
						}
					} else if (id == ids.s2cEntityEvent && localPlayerId != Integer.MIN_VALUE && data.length >= body + 5) {
						int entityId = readInt(data, body);
						byte eventId = data[body + 4];
						if (entityId == localPlayerId && eventId == EntityEvent.PROTECTED_FROM_DEATH) {
							builder.onTotemPop();
						}
					}
					continue;
				}

				if (!loaded) {
					if (id == ids.c2sPlayerLoaded) {
						loaded = true;
					}
					continue;
				}

				if (id == ids.c2sSetCarriedItem && data.length >= body + 2) {
					int slot = readShort(data, body);
					usingMainHand = false;
					builder.onClientSlotSwitch(slot);
				} else if (id == ids.c2sAttack) {
					builder.onMainHandAction();
				} else if (id == ids.c2sInteract) {
					VarInts.Decoded eid = VarInts.readVarInt(data, body);
					VarInts.Decoded hand = eid == null ? null : VarInts.readVarInt(data, eid.nextOffset());
					if (hand != null && hand.value() == 0) {
						builder.onMainHandAction();
					}
				} else if (id == ids.c2sUseItemOn) {
					VarInts.Decoded hand = VarInts.readVarInt(data, body);
					if (hand != null && hand.value() == 0) {
						builder.onMainHandAction();
					}
				} else if (id == ids.c2sUseItem) {
					VarInts.Decoded hand = VarInts.readVarInt(data, body);
					if (hand != null) {
						if (hand.value() == 0) {
							usingMainHand = true;
							builder.onMainHandAction();
						} else {
							usingMainHand = false;
						}
					}
				} else if (id == ids.c2sPlayerAction) {
					VarInts.Decoded act = VarInts.readVarInt(data, body);
					if (act != null) {
						usingMainHand = handlePlayerAction(act.value(), data, act.nextOffset(), usingMainHand,
							minWorldY, maxWorldY, builder);
					}
				}
			}
		}

		SlotDwellPlan plan = builder.build();
		EncoderLog.LOGGER.info("Slot pre-pass: {} switches, {} kept, {} dropped",
			plan.totalSwitches(), plan.keptCount(), plan.totalSwitches() - plan.keptCount());
		return plan;
	}

	/** Online pass applying a pre-computed {@link SlotDwellPlan}. */
	public static final class Pass implements PreprocessPass {
		private final SlotDwellPlan plan;
		private int ordinal;
		private long dropped;

		public Pass(SlotDwellPlan plan) {
			this.plan = plan;
		}

		@Override
		public List<Packet<?>> process(List<Packet<?>> packets, PreprocessContext ctx) {
			List<Packet<?>> out = null;
			for (int i = 0; i < packets.size(); i++) {
				Packet<?> packet = packets.get(i);
				if (packet instanceof ServerboundSetCarriedItemPacket carried) {
					int index = ordinal++;
					if (!plan.shouldKeep(index, carried.getSlot())) {
						if (out == null) {
							out = new ArrayList<>(packets.subList(0, i));
						}
						dropped++;
						continue;
					}
				}
				if (out != null) {
					out.add(packet);
				}
			}
			return out == null ? packets : out;
		}

		@Override
		public void collectStats(Map<String, Long> out) {
			out.put("idle_slot_switches_dropped", dropped);
		}
	}

	private static boolean handlePlayerAction(int action, byte[] data, int posOffset, boolean usingMainHand,
											  int minWorldY, int maxWorldY, SlotDwellPlan.Builder builder) {
		switch (action) {
			case ACTION_START_DESTROY, ACTION_CHANGE_DESTROY_DIR, ACTION_STOP_DESTROY -> {
				if (data.length >= posOffset + 8 && inWorldY(readLong(data, posOffset), minWorldY, maxWorldY)) {
					builder.onMainHandAction();
				}
			}
			case ACTION_ABORT_DESTROY -> {
			}
			case ACTION_DROP_ALL, ACTION_DROP_ITEM, ACTION_SWAP_OFFHAND, ACTION_STAB -> builder.onMainHandAction();
			case ACTION_RELEASE_USE -> {
				if (usingMainHand) {
					builder.onMainHandAction();
				}
				return false;
			}
			default -> {
			}
		}
		return usingMainHand;
	}

	private static boolean inWorldY(long packedPos, int minWorldY, int maxWorldY) {
		int y = (int) (packedPos & 0xFFF);
		if (y >= 2048) {
			y -= 4096;
		}
		return y >= minWorldY && y < maxWorldY;
	}

	private record Ids(
		int s2cLogin,
		int s2cRespawn,
		int s2cSetHeldSlot,
		int s2cEntityEvent,
		int c2sPlayerLoaded,
		int c2sSetCarriedItem,
		int c2sAttack,
		int c2sInteract,
		int c2sUseItemOn,
		int c2sUseItem,
		int c2sPlayerAction
	) {
		private static volatile Ids cached;

		static Ids resolve() {
			Ids ids = cached;
			if (ids != null) {
				return ids;
			}
			Map<PacketType<?>, Integer> s2c = new HashMap<>();
			GameProtocols.CLIENTBOUND_TEMPLATE.details().listPackets(s2c::put);
			Map<PacketType<?>, Integer> c2s = new HashMap<>();
			GameProtocols.SERVERBOUND_TEMPLATE.details().listPackets(c2s::put);
			ids = new Ids(
				idOf(s2c, GamePacketTypes.CLIENTBOUND_LOGIN),
				idOf(s2c, GamePacketTypes.CLIENTBOUND_RESPAWN),
				idOf(s2c, GamePacketTypes.CLIENTBOUND_SET_HELD_SLOT),
				idOf(s2c, GamePacketTypes.CLIENTBOUND_ENTITY_EVENT),
				idOf(c2s, GamePacketTypes.SERVERBOUND_PLAYER_LOADED),
				idOf(c2s, GamePacketTypes.SERVERBOUND_SET_CARRIED_ITEM),
				idOf(c2s, GamePacketTypes.SERVERBOUND_ATTACK),
				idOf(c2s, GamePacketTypes.SERVERBOUND_INTERACT),
				idOf(c2s, GamePacketTypes.SERVERBOUND_USE_ITEM_ON),
				idOf(c2s, GamePacketTypes.SERVERBOUND_USE_ITEM),
				idOf(c2s, GamePacketTypes.SERVERBOUND_PLAYER_ACTION)
			);
			cached = ids;
			return ids;
		}

		private static int idOf(Map<PacketType<?>, Integer> map, PacketType<?> type) {
			Integer id = map.get(type);
			if (id == null) {
				throw new IllegalStateException("Missing play packet id for " + type);
			}
			return id;
		}
	}

	private static int readShort(byte[] data, int offset) {
		return ByteBuffer.wrap(data, offset, 2).getShort();
	}

	private static int readInt(byte[] data, int offset) {
		return ByteBuffer.wrap(data, offset, 4).getInt();
	}

	private static long readLong(byte[] data, int offset) {
		return ByteBuffer.wrap(data, offset, 8).getLong();
	}
}
