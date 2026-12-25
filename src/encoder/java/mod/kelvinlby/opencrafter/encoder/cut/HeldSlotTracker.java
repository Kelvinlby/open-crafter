package mod.kelvinlby.opencrafter.encoder.cut;

import mod.kelvinlby.opencrafter.encoder.format.Phase;
import mod.kelvinlby.opencrafter.encoder.format.Rec;

/**
 * Follows the selected hotbar slot the way the replay's slot pruning sees it: a client switch only
 * counts once the main hand acts in that slot. Pruning looks at the whole recording, so a clip has
 * to carry both the slot the player had sent and the one a pruned replay would still show.
 */
final class HeldSlotTracker {
	private static final int TOTEM_POP_EVENT = 35;

	/** What a record means for the slot switch that is currently undecided. */
	enum Change { NONE, SWITCHED, USED }

	private boolean loaded;
	private int localPlayerId = Integer.MIN_VALUE;
	private int sentSlot = -1;
	private int usedSlot = -1;
	private boolean undecided;

	/** The slot last selected by either side, -1 if unknown. */
	int sentSlot() {
		return sentSlot;
	}

	/** The slot last set by the server or used by the player, -1 if unknown. */
	int usedSlot() {
		return usedSlot;
	}

	/** True while the player holds a slot it switched to but has not used yet. */
	boolean undecided() {
		return undecided;
	}

	Change accept(Rec rec) throws CutException {
		if (rec.gap() || rec.phase() != Phase.PLAY || rec.data().length == 0) {
			return Change.NONE;
		}
		WireReader r = new WireReader(rec.data());
		int id = r.readVarInt();
		return rec.c2s() ? acceptC2S(id, r) : acceptS2C(id, r);
	}

	private Change acceptS2C(int id, WireReader r) throws CutException {
		switch (id) {
			case Protocol777.S2C_LOGIN -> {
				localPlayerId = r.readInt();
				return serverSlot(-1);
			}
			case Protocol777.S2C_RESPAWN -> {
				return serverSlot(-1);
			}
			case Protocol777.S2C_SET_HELD_SLOT -> {
				return serverSlot(r.readVarInt());
			}
			case Protocol777.S2C_ENTITY_EVENT -> {
				return r.readInt() == localPlayerId && r.readByte() == TOTEM_POP_EVENT ? used() : Change.NONE;
			}
			default -> {
				return Change.NONE;
			}
		}
	}

	private Change acceptC2S(int id, WireReader r) throws CutException {
		if (!loaded) {
			loaded = id == Protocol777.C2S_PLAYER_LOADED;
			return Change.NONE;
		}
		return switch (id) {
			case Protocol777.C2S_SET_CARRIED_ITEM -> clientSlot(r.readShort());
			case Protocol777.C2S_ATTACK -> used();
			case Protocol777.C2S_INTERACT -> {
				r.readVarInt(); // entity id
				yield r.readVarInt() == 0 ? used() : Change.NONE;
			}
			case Protocol777.C2S_USE_ITEM_ON, Protocol777.C2S_USE_ITEM -> r.readVarInt() == 0 ? used() : Change.NONE;
			case Protocol777.C2S_PLAYER_ACTION -> usesMainHand(r.readVarInt(), r) ? used() : Change.NONE;
			default -> Change.NONE;
		};
	}

	/** Releasing an item needs no case: the use before it already counted for the same slot. */
	private static boolean usesMainHand(int action, WireReader r) throws CutException {
		return switch (action) {
			case Protocol777.ACTION_START_DESTROY, Protocol777.ACTION_CHANGE_DESTROY_DIRECTION, Protocol777.ACTION_STOP_DESTROY ->
				inDefaultWorldHeight(r.readLong());
			case Protocol777.ACTION_DROP_ALL, Protocol777.ACTION_DROP_ITEM, Protocol777.ACTION_SWAP_OFFHAND, Protocol777.ACTION_STAB -> true;
			default -> false;
		};
	}

	/** Same bounds as {@code EncodeConfig.Preprocess.minWorldY/maxWorldY} by default. */
	private static boolean inDefaultWorldHeight(long packedPos) {
		int y = (int) (packedPos << 52 >> 52);
		return y >= -64 && y < 320;
	}

	private Change serverSlot(int slot) {
		sentSlot = slot;
		usedSlot = slot;
		undecided = false;
		return Change.SWITCHED;
	}

	private Change clientSlot(int slot) {
		sentSlot = slot;
		undecided = true;
		return Change.SWITCHED;
	}

	private Change used() {
		usedSlot = sentSlot;
		undecided = false;
		return Change.USED;
	}
}
