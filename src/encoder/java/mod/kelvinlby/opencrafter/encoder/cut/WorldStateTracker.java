package mod.kelvinlby.opencrafter.encoder.cut;

import mod.kelvinlby.opencrafter.encoder.format.Phase;
import mod.kelvinlby.opencrafter.encoder.format.Rec;
import org.jspecify.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Tracks exact Minecraft 26.3 (protocol 777) client state across a recording so non-clip prefixes
 * can be collapsed into a minimal, lossless state snapshot without launching a Minecraft client.
 *
 * <p>Fail-fast contract: every unknown packet ID, malformed payload, unbalanced bundle delimiter,
 * gap marker, or non-finite value throws {@link CutException}.
 */
final class WorldStateTracker {
	/** A dig without a punch for this long is stale; the replay aborts it too. */
	private static final long STALE_DIG_MICROS = 2_000_000L;
	private static final int MAX_DIG_TICKS = 400;

	private final double defaultTps;
	private final HeldSlotTracker heldSlots = new HeldSlotTracker();

	// ---- Bootstrap / Configuration phase ---------------------------------------------------------
	private final List<Rec> loginPackets = new ArrayList<>();
	private final List<Rec> configPackets = new ArrayList<>();
	private boolean inPlay;
	private boolean seenLogin;
	private boolean seenPlayerLoaded;
	private boolean replayLoadSettled;
	private long playerLoadedPacketMicros = -1;
	private int initialChunksReceived;
	private long loadedMicros = -1;
	private boolean inBundle;

	// ---- Active era (reset on Login or StartConfiguration) ---------------------------------------
	private @Nullable Rec loginPacket;
	private int localPlayerId = Integer.MIN_VALUE;
	private @Nullable Rec lastRespawn;

	// ---- TPS / World time / Border ---------------------------------------------------------------
	private double activeTps;
	private boolean tickingFrozen;
	private @Nullable Rec lastTickingState;
	private @Nullable Rec lastSetTime;
	private long lastSetTimeMicros;
	/** The server sends the day clocks once at join; later SetTime packets only carry the game time. */
	private final LinkedHashMap<Integer, WorldClock> worldClocks = new LinkedHashMap<>();
	private long gameTime;
	private String dimension = "";
	private @Nullable Float rainLevel;
	private @Nullable Float thunderLevel;
	private @Nullable BorderState border;

	// ---- Chunks (reset on Login or Respawn) ------------------------------------------------------
	private @Nullable Rec lastChunkCacheRadius;
	private @Nullable Rec lastChunkCacheCenter;
	private @Nullable Rec lastSimulationDistance;
	private final LinkedHashMap<Long, ChunkState> liveChunks = new LinkedHashMap<>();

	// ---- Entities (reset on Login or Respawn) ----------------------------------------------------
	private final LinkedHashMap<Integer, EntityState> liveEntities = new LinkedHashMap<>();
	private @Nullable EntityExtras localPlayerExtras;

	// ---- Local player motion / input / state -----------------------------------------------------
	private WireReader.PosMoveRot localPlayerMotion = new WireReader.PosMoveRot(WireReader.Vec3d.ZERO, WireReader.Vec3d.ZERO, 0.0F, 0.0F);
	private boolean hasLocalPlayerPos;
	private boolean hasLocalPlayerRot;
	private boolean localOnGround;
	private boolean localHorizontalCollision;
	private @Nullable byte[] lastPlayerInput;
	private @Nullable Boolean localSprinting;
	private @Nullable byte[] lastC2SAbilities;
	private @Nullable byte[] lastC2SMoveVehicle;
	private @Nullable OpenDig openDig;
	private @Nullable Rec lastS2CAbilities;
	private @Nullable Rec lastHealth;
	private @Nullable Rec lastExperience;
	private @Nullable Rec lastCamera;
	private @Nullable Rec lastCombatKill;
	private final LinkedHashMap<String, TimedCooldown> cooldowns = new LinkedHashMap<>();
	private @Nullable Rec lastOpLevelEvent;
	private @Nullable Rec lastReducedDebugEvent;

	// ---- Inventory & open containers (journal resets on ContainerSetContent(0)) ------------------
	private final List<Rec> inventoryJournal = new ArrayList<>();
	private final LinkedHashMap<Integer, OpenContainerState> openContainers = new LinkedHashMap<>();
	private int openPlayerInvClicksSinceClose;

	// ---- Global world / UI / server metadata -----------------------------------------------------
	private @Nullable Rec lastDifficulty;
	private final LinkedHashMap<Integer, Rec> gameEvents = new LinkedHashMap<>();
	private final List<Rec> gameRuleValues = new ArrayList<>();
	private @Nullable Rec lastDefaultSpawn;
	private @Nullable Rec lastServerData;
	private @Nullable Rec lastCommands;
	private @Nullable Rec lastUpdateRecipes;
	private @Nullable Rec lastUpdateTags;
	private final List<Rec> recipeBookOps = new ArrayList<>();
	private @Nullable Rec lastRecipeBookSettings;
	private final List<Rec> advancementUpdates = new ArrayList<>();
	private @Nullable Rec lastAdvancementsTab;
	private final List<Rec> customPayloads = new ArrayList<>();
	private final List<Rec> playerInfoOps = new ArrayList<>();
	private final List<Rec> scoreboardOps = new ArrayList<>();
	private final LinkedHashMap<ScoreKey, Rec> scores = new LinkedHashMap<>();
	private final LinkedHashMap<UUID, BossBarState> bossBars = new LinkedHashMap<>();
	private final List<Rec> mapItemData = new ArrayList<>();
	private final List<Rec> waypoints = new ArrayList<>();
	private @Nullable Rec lastTabList;
	private @Nullable Rec lastPostEffects;
	private @Nullable Rec lastCustomReportDetails;
	private @Nullable Rec lastServerLinks;
	private final List<Rec> resourcePackOps = new ArrayList<>();
	private @Nullable Rec activeDialog;

	WorldStateTracker(double defaultTps) {
		this.defaultTps = defaultTps;
		this.activeTps = defaultTps;
	}

	/** Must be fed every record by the caller, also those after the last snapshot. */
	HeldSlotTracker heldSlots() {
		return heldSlots;
	}

	boolean seenLogin() {
		return seenLogin;
	}

	boolean seenPlayerLoaded() {
		return seenPlayerLoaded;
	}

	long loadedMicros() {
		return loadedMicros;
	}

	boolean inBundle() {
		return inBundle;
	}

	double activeTps() {
		return activeTps;
	}

	int liveChunkCount() {
		return liveChunks.size();
	}

	int liveEntityCount() {
		return liveEntities.size();
	}

	void accept(Rec rec) throws CutException {
		if (rec.gap()) {
			throw new CutException("Recording contains a packet gap at " + rec.timeMicros() + " us; refusing to cut incomplete state");
		}
		Phase phase = rec.phase();
		if (phase == Phase.HANDSHAKING || phase == Phase.STATUS) {
			return;
		}
		if (phase == Phase.LOGIN) {
			if (!rec.c2s()) {
				loginPackets.add(rec);
			}
			return;
		}
		if (phase == Phase.CONFIGURATION) {
			if (inPlay) {
				resetPlayEra();
				configPackets.clear();
				inPlay = false;
			}
			if (!rec.c2s()) {
				configPackets.add(rec);
			}
			return;
		}
		if (phase != Phase.PLAY) {
			throw new CutException("Unexpected recording phase: " + phase);
		}
		inPlay = true;
		byte[] data = rec.data();
		if (data.length == 0) {
			throw new CutException("Empty PLAY packet at " + rec.timeMicros() + " us");
		}
		WireReader r = new WireReader(data);
		int id = r.readVarInt();
		if (rec.c2s()) {
			acceptC2S(id, r, rec);
		} else {
			acceptS2C(id, r, rec);
		}
	}

	// ---- S2C PLAY handling -----------------------------------------------------------------------

	private void acceptS2C(int id, WireReader r, Rec rec) throws CutException {
		if (!Protocol777.isKnownS2CPlay(id)) {
			throw new CutException("Unknown S2C PLAY packet ID " + id + " at " + rec.timeMicros() + " us");
		}
		switch (id) {
			case Protocol777.S2C_BUNDLE_DELIMITER -> {
				if (r.remaining() != 0) {
					throw new CutException("Bundle delimiter has unexpected payload (" + r.remaining() + " bytes)");
				}
				inBundle = !inBundle;
			}
			case Protocol777.S2C_START_CONFIGURATION -> {
				if (inBundle) {
					throw new CutException("StartConfiguration inside open bundle");
				}
				resetPlayEra();
				configPackets.clear();
				inPlay = false;
			}
			case Protocol777.S2C_LOGIN -> handleLogin(r, rec);
			case Protocol777.S2C_RESPAWN -> handleRespawn(r, rec);

			// ---- Chunks ----
			case Protocol777.S2C_SET_CHUNK_CACHE_RADIUS -> {
				r.readVarInt();
				lastChunkCacheRadius = rec;
			}
			case Protocol777.S2C_SET_CHUNK_CACHE_CENTER -> {
				r.readVarInt();
				r.readVarInt();
				lastChunkCacheCenter = rec;
			}
			case Protocol777.S2C_SET_SIMULATION_DISTANCE -> {
				r.readVarInt();
				lastSimulationDistance = rec;
			}
			case Protocol777.S2C_LEVEL_CHUNK_WITH_LIGHT -> {
				int cx = r.readInt();
				int cz = r.readInt();
				liveChunks.put(WireReader.chunkKey(cx, cz), new ChunkState(rec));
				initialChunksReceived++;
				if (seenPlayerLoaded && !replayLoadSettled
					&& (initialChunksReceived >= 9 || rec.timeMicros() - playerLoadedPacketMicros > 1_000_000L)) {
					loadedMicros = rec.timeMicros();
					replayLoadSettled = true;
				}
			}
			case Protocol777.S2C_FORGET_LEVEL_CHUNK -> {
				long key = WireReader.chunkPosLongToKey(r.readLong());
				liveChunks.remove(key);
			}
			case Protocol777.S2C_LIGHT_UPDATE -> {
				int cx = r.readVarInt();
				int cz = r.readVarInt();
				ChunkState chunk = liveChunks.get(WireReader.chunkKey(cx, cz));
				if (chunk != null) {
					chunk.updates.add(rec);
				}
			}
			case Protocol777.S2C_BLOCK_UPDATE, Protocol777.S2C_ADD_TRANSIENT_BLOCK -> {
				long key = WireReader.blockPosToChunkKey(r.readLong());
				ChunkState chunk = liveChunks.get(key);
				if (chunk != null) {
					chunk.updates.add(rec);
				}
			}
			case Protocol777.S2C_SECTION_BLOCKS_UPDATE -> {
				long key = WireReader.sectionPosToChunkKey(r.readLong());
				ChunkState chunk = liveChunks.get(key);
				if (chunk != null) {
					chunk.updates.add(rec);
				}
			}
			case Protocol777.S2C_BLOCK_ENTITY_DATA -> {
				long packedPos = r.readLong();
				ChunkState chunk = liveChunks.get(WireReader.blockPosToChunkKey(packedPos));
				if (chunk != null) {
					chunk.blockEntities.put(packedPos, rec);
				}
			}
			case Protocol777.S2C_BLOCK_EVENT -> {
				long packedPos = r.readLong();
				int b0 = r.readUnsignedByte();
				r.readUnsignedByte();
				r.readVarInt();
				ChunkState chunk = liveChunks.get(WireReader.blockPosToChunkKey(packedPos));
				if (chunk != null) {
					chunk.blockEvents.put(new BlockEventKey(packedPos, b0), rec);
				}
			}
			case Protocol777.S2C_CHUNKS_BIOMES -> handleChunksBiomes(r, rec);

			// ---- Entities ----
			case Protocol777.S2C_ADD_ENTITY -> handleAddEntity(r, rec);
			case Protocol777.S2C_REMOVE_ENTITIES -> handleRemoveEntities(r);
			case Protocol777.S2C_MOVE_ENTITY_POS -> handleMoveEntityPos(r, false);
			case Protocol777.S2C_MOVE_ENTITY_POS_ROT -> handleMoveEntityPos(r, true);
			case Protocol777.S2C_MOVE_ENTITY_ROT -> handleMoveEntityRot(r);
			case Protocol777.S2C_ENTITY_POSITION_SYNC -> handleEntityPositionSync(r);
			case Protocol777.S2C_TELEPORT_ENTITY -> handleTeleportEntity(r);
			case Protocol777.S2C_ROTATE_HEAD -> handleRotateHead(r);
			case Protocol777.S2C_SET_ENTITY_MOTION -> handleSetEntityMotion(r);
			case Protocol777.S2C_MOVE_MINECART_ALONG_TRACK -> {
				int eid = r.readVarInt();
				EntityState entity = liveEntities.get(eid);
				if (entity != null) {
					entity.lastMinecartMove = rec;
				}
			}
			case Protocol777.S2C_SET_ENTITY_DATA -> {
				int eid = r.readVarInt();
				EntityExtras extras = extrasFor(eid);
				if (extras != null) {
					extras.entityDataPackets.add(rec);
				}
			}
			case Protocol777.S2C_SET_EQUIPMENT -> {
				int eid = r.readVarInt();
				EntityExtras extras = extrasFor(eid);
				if (extras != null) {
					extras.equipmentPackets.add(rec);
				}
			}
			case Protocol777.S2C_UPDATE_ATTRIBUTES -> {
				int eid = r.readVarInt();
				EntityExtras extras = extrasFor(eid);
				if (extras != null) {
					extras.attributePackets.add(rec);
				}
			}
			case Protocol777.S2C_PROJECTILE_POWER -> {
				int eid = r.readVarInt();
				r.readDouble();
				EntityState entity = liveEntities.get(eid);
				if (entity != null) {
					entity.lastProjectilePower = rec;
				}
			}
			case Protocol777.S2C_SET_PASSENGERS -> handleSetPassengers(r);
			case Protocol777.S2C_SET_ENTITY_LINK -> {
				int sourceId = r.readInt();
				int destId = r.readInt();
				EntityExtras extras = extrasFor(sourceId);
				if (extras != null) {
					extras.leashDestId = destId;
					extras.leashPacket = destId == 0 ? null : rec;
				}
			}
			case Protocol777.S2C_UPDATE_MOB_EFFECT -> handleUpdateMobEffect(r, rec);
			case Protocol777.S2C_REMOVE_MOB_EFFECT -> {
				int eid = r.readVarInt();
				int effectId = r.readVarInt();
				EntityExtras extras = extrasFor(eid);
				if (extras != null) {
					extras.mobEffects.remove(effectId);
				}
			}
			case Protocol777.S2C_ENTITY_EVENT -> {
				int eid = r.readInt();
				byte eventId = r.readByte();
				if (eid == localPlayerId) {
					if (eventId >= 24 && eventId <= 28) {
						lastOpLevelEvent = rec;
					} else if (eventId == 22 || eventId == 23) {
						lastReducedDebugEvent = rec;
					}
				}
			}

			// ---- Local player ----
			case Protocol777.S2C_PLAYER_POSITION -> handlePlayerPosition(r);
			case Protocol777.S2C_PLAYER_ROTATION -> handlePlayerRotation(r);
			case Protocol777.S2C_PLAYER_LOOK_AT -> {
				// Rarely used server forced look; subsequent MovePlayer updates rotation anyway.
			}
			case Protocol777.S2C_MOVE_VEHICLE -> {
				// Server vehicle correction; tracked through entity/C2S vehicle position.
			}
			case Protocol777.S2C_PLAYER_ABILITIES -> lastS2CAbilities = rec;
			case Protocol777.S2C_SET_HEALTH -> lastHealth = rec;
			case Protocol777.S2C_SET_EXPERIENCE -> lastExperience = rec;
			case Protocol777.S2C_SET_HELD_SLOT -> {
				// Followed by HeldSlotTracker.
			}
			case Protocol777.S2C_SET_CAMERA -> {
				r.readVarInt();
				lastCamera = rec;
			}
			case Protocol777.S2C_PLAYER_COMBAT_KILL -> lastCombatKill = rec;
			case Protocol777.S2C_COOLDOWN -> {
				String group = r.readString(32767);
				int duration = r.readVarInt();
				if (duration <= 0) {
					cooldowns.remove(group);
				} else {
					cooldowns.put(group, new TimedCooldown(group, duration, rec.timeMicros()));
				}
			}

			// ---- Containers & Inventory ----
			case Protocol777.S2C_OPEN_SCREEN -> {
				int cid = r.readVarInt();
				OpenContainerState st = new OpenContainerState(cid, rec);
				openContainers.put(cid, st);
				inventoryJournal.add(rec);
			}
			case Protocol777.S2C_MOUNT_SCREEN_OPEN -> {
				int cid = r.readVarInt();
				r.readVarInt();
				r.readInt();
				OpenContainerState st = new OpenContainerState(cid, rec);
				openContainers.put(cid, st);
				inventoryJournal.add(rec);
			}
			case Protocol777.S2C_CONTAINER_CLOSE -> {
				int cid = r.readVarInt();
				openContainers.remove(cid);
				if (cid == 0) {
					openPlayerInvClicksSinceClose = 0;
				}
				inventoryJournal.add(rec);
			}
			case Protocol777.S2C_CONTAINER_SET_CONTENT -> {
				int cid = r.readVarInt();
				if (cid == 0) {
					// Full authoritative snapshot of player inventory 0: supersedes all prior inventory-0 history.
					inventoryJournal.clear();
					openPlayerInvClicksSinceClose = 0;
					inventoryJournal.add(rec);
					// Preserve any currently-open external container packets after the reset.
					for (OpenContainerState open : openContainers.values()) {
						open.appendTo(inventoryJournal);
					}
				} else {
					OpenContainerState open = openContainers.get(cid);
					if (open != null) {
						open.setContent(rec);
					}
					inventoryJournal.add(rec);
				}
			}
			case Protocol777.S2C_CONTAINER_SET_SLOT -> {
				int cid = r.readVarInt();
				r.readVarInt(); // stateId
				r.readShort();  // slot
				if (cid > 0) {
					OpenContainerState open = openContainers.get(cid);
					if (open != null) {
						open.slots.add(rec);
					}
				}
				inventoryJournal.add(rec);
			}
			case Protocol777.S2C_CONTAINER_SET_DATA -> {
				int cid = r.readVarInt();
				short dataId = r.readShort();
				r.readShort();
				OpenContainerState open = openContainers.get(cid);
				if (open != null) {
					open.data.put(dataId, rec);
				}
				inventoryJournal.add(rec);
			}
			case Protocol777.S2C_MERCHANT_OFFERS -> {
				int cid = r.readVarInt();
				OpenContainerState open = openContainers.get(cid);
				if (open != null) {
					open.merchantOffers = rec;
				}
				inventoryJournal.add(rec);
			}
			case Protocol777.S2C_SET_PLAYER_INVENTORY -> {
				r.readVarInt(); // slot
				inventoryJournal.add(rec);
			}
			case Protocol777.S2C_SET_CURSOR_ITEM -> inventoryJournal.add(rec);

			// ---- Time / TPS / Weather / Border / World ----
			case Protocol777.S2C_TICKING_STATE -> {
				float rate = r.readFloat();
				boolean frozen = r.readBoolean();
				if (rate <= 0.0F || rate > 1000.0F) {
					throw new CutException("Implausible TickingState rate " + rate + " at " + rec.timeMicros() + " us");
				}
				activeTps = rate;
				tickingFrozen = frozen;
				lastTickingState = rec;
			}
			case Protocol777.S2C_SET_TIME -> handleSetTime(r, rec);
			case Protocol777.S2C_CHANGE_DIFFICULTY -> lastDifficulty = rec;
			case Protocol777.S2C_GAME_EVENT -> handleGameEvent(r, rec);
			case Protocol777.S2C_GAME_RULE_VALUES -> gameRuleValues.add(rec);
			case Protocol777.S2C_INITIALIZE_BORDER -> handleInitializeBorder(r, rec);
			case Protocol777.S2C_SET_BORDER_CENTER -> {
				double cx = r.readDouble();
				double cz = r.readDouble();
				if (border == null) {
					border = BorderState.empty();
				}
				border.centerPacket = rec;
				border.centerX = cx;
				border.centerZ = cz;
			}
			case Protocol777.S2C_SET_BORDER_SIZE -> {
				double size = r.readDouble();
				if (border == null) {
					border = BorderState.empty();
				}
				border.oldSize = size;
				border.newSize = size;
				border.lerpTimeMs = 0;
				border.lerpStartMicros = rec.timeMicros();
				border.hasExplicitSize = true;
			}
			case Protocol777.S2C_SET_BORDER_LERP_SIZE -> {
				double oldSize = r.readDouble();
				double newSize = r.readDouble();
				long lerpMs = r.readVarLong();
				if (border == null) {
					border = BorderState.empty();
				}
				border.oldSize = oldSize;
				border.newSize = newSize;
				border.lerpTimeMs = lerpMs;
				border.lerpStartMicros = rec.timeMicros();
				border.hasExplicitSize = true;
			}
			case Protocol777.S2C_SET_BORDER_WARNING_DELAY -> {
				r.readVarInt();
				if (border == null) {
					border = BorderState.empty();
				}
				border.warningDelayPacket = rec;
			}
			case Protocol777.S2C_SET_BORDER_WARNING_DISTANCE -> {
				r.readVarInt();
				if (border == null) {
					border = BorderState.empty();
				}
				border.warningDistancePacket = rec;
			}
			case Protocol777.S2C_SET_DEFAULT_SPAWN_POSITION -> lastDefaultSpawn = rec;
			case Protocol777.S2C_SERVER_DATA -> lastServerData = rec;
			case Protocol777.S2C_COMMANDS -> lastCommands = rec;
			case Protocol777.S2C_UPDATE_RECIPES -> lastUpdateRecipes = rec;
			case Protocol777.S2C_UPDATE_TAGS -> lastUpdateTags = rec;
			case Protocol777.S2C_RECIPE_BOOK_ADD -> {
				// Only retain replace=true snapshots; mid-session replace=false packets trigger stale unlock toasts.
				byte[] data = rec.data();
				if (data.length >= 2 && data[data.length - 1] != 0) {
					recipeBookOps.clear();
					recipeBookOps.add(rec);
				}
			}
			case Protocol777.S2C_RECIPE_BOOK_REMOVE -> recipeBookOps.add(rec);
			case Protocol777.S2C_RECIPE_BOOK_SETTINGS -> lastRecipeBookSettings = rec;
			case Protocol777.S2C_UPDATE_ADVANCEMENTS -> {
				// Only retain reset=true snapshots; mid-session reset=false packets trigger stale advancement toasts.
				boolean reset = r.readBoolean();
				if (reset) {
					advancementUpdates.clear();
					advancementUpdates.add(rec);
				}
			}
			case Protocol777.S2C_SELECT_ADVANCEMENTS_TAB -> lastAdvancementsTab = rec;
			case Protocol777.S2C_CUSTOM_PAYLOAD -> customPayloads.add(rec);
			case Protocol777.S2C_PLAYER_INFO_UPDATE, Protocol777.S2C_PLAYER_INFO_REMOVE -> playerInfoOps.add(rec);
			case Protocol777.S2C_SET_OBJECTIVE, Protocol777.S2C_SET_DISPLAY_OBJECTIVE, Protocol777.S2C_SET_PLAYER_TEAM -> scoreboardOps.add(rec);
			case Protocol777.S2C_SET_SCORE -> {
				String owner = r.readString(32767);
				String objective = r.readString(32767);
				scores.put(new ScoreKey(owner, objective), rec);
			}
			case Protocol777.S2C_RESET_SCORE -> {
				String owner = r.readString(32767);
				boolean hasObjective = r.readBoolean();
				if (hasObjective) {
					String objective = r.readString(32767);
					scores.remove(new ScoreKey(owner, objective));
				} else {
					scores.keySet().removeIf(k -> k.owner.equals(owner));
				}
			}
			case Protocol777.S2C_BOSS_EVENT -> handleBossEvent(r, rec);
			case Protocol777.S2C_MAP_ITEM_DATA -> mapItemData.add(rec);
			case Protocol777.S2C_WAYPOINT -> waypoints.add(rec);
			case Protocol777.S2C_TAB_LIST -> lastTabList = rec;
			case Protocol777.S2C_POST_EFFECTS -> lastPostEffects = rec;
			case Protocol777.S2C_CUSTOM_REPORT_DETAILS -> lastCustomReportDetails = rec;
			case Protocol777.S2C_SERVER_LINKS -> lastServerLinks = rec;
			case Protocol777.S2C_RESOURCE_PACK_PUSH, Protocol777.S2C_RESOURCE_PACK_POP -> resourcePackOps.add(rec);
			case Protocol777.S2C_SHOW_DIALOG -> activeDialog = rec;
			case Protocol777.S2C_CLEAR_DIALOG -> activeDialog = null;

			// ---- Verified transient / ephemeral / live-link-only S2C packets (safe to drop in cut gaps) ----
			case Protocol777.S2C_ANIMATE,
				 Protocol777.S2C_AWARD_STATS,
				 Protocol777.S2C_BLOCK_CHANGED_ACK,
				 Protocol777.S2C_BLOCK_DESTRUCTION,
				 Protocol777.S2C_CHUNK_BATCH_FINISHED,
				 Protocol777.S2C_CHUNK_BATCH_START,
				 Protocol777.S2C_CLEAR_TITLES,
				 Protocol777.S2C_COMMAND_SUGGESTIONS,
				 Protocol777.S2C_COOKIE_REQUEST,
				 Protocol777.S2C_CUSTOM_CHAT_COMPLETIONS,
				 Protocol777.S2C_DAMAGE_EVENT,
				 Protocol777.S2C_DEBUG_BLOCK_VALUE,
				 Protocol777.S2C_DEBUG_CHUNK_VALUE,
				 Protocol777.S2C_DEBUG_ENTITY_VALUE,
				 Protocol777.S2C_DEBUG_EVENT,
				 Protocol777.S2C_DEBUG_SAMPLE,
				 Protocol777.S2C_DELETE_CHAT,
				 Protocol777.S2C_DISCONNECT,
				 Protocol777.S2C_DISGUISED_CHAT,
				 Protocol777.S2C_EXPLODE,
				 Protocol777.S2C_GAME_TEST_HIGHLIGHT_POS,
				 Protocol777.S2C_HURT_ANIMATION,
				 Protocol777.S2C_KEEP_ALIVE,
				 Protocol777.S2C_LEVEL_EVENT,
				 Protocol777.S2C_LEVEL_PARTICLES,
				 Protocol777.S2C_LOW_DISK_SPACE_WARNING,
				 Protocol777.S2C_OPEN_BOOK,
				 Protocol777.S2C_OPEN_SIGN_EDITOR,
				 Protocol777.S2C_PING,
				 Protocol777.S2C_PONG_RESPONSE,
				 Protocol777.S2C_PLACE_GHOST_RECIPE,
				 Protocol777.S2C_PLAYER_CHAT,
				 Protocol777.S2C_PLAYER_COMBAT_END,
				 Protocol777.S2C_PLAYER_COMBAT_ENTER,
				 Protocol777.S2C_SET_ACTION_BAR_TEXT,
				 Protocol777.S2C_SET_SUBTITLE_TEXT,
				 Protocol777.S2C_SET_TITLE_TEXT,
				 Protocol777.S2C_SET_TITLES_ANIMATION,
				 Protocol777.S2C_SOUND_ENTITY,
				 Protocol777.S2C_SOUND,
				 Protocol777.S2C_STOP_SOUND,
				 Protocol777.S2C_STORE_COOKIE,
				 Protocol777.S2C_SWING_ANIMATION,
				 Protocol777.S2C_SYSTEM_CHAT,
				 Protocol777.S2C_TAG_QUERY,
				 Protocol777.S2C_TAKE_ITEM_ENTITY,
				 Protocol777.S2C_TEST_INSTANCE_BLOCK_STATUS,
				 Protocol777.S2C_TICKING_STEP,
				 Protocol777.S2C_TRANSFER -> {
				// Intentionally dropped in non-clip prefix.
			}
			default -> throw new CutException("Unhandled S2C PLAY packet ID " + id + " at " + rec.timeMicros() + " us");
		}
	}

	// ---- C2S PLAY handling -----------------------------------------------------------------------

	private void acceptC2S(int id, WireReader r, Rec rec) throws CutException {
		if (!Protocol777.isKnownC2SPlay(id)) {
			throw new CutException("Unknown C2S PLAY packet ID " + id + " at " + rec.timeMicros() + " us");
		}
		switch (id) {
			case Protocol777.C2S_PLAYER_LOADED -> {
				if (!seenPlayerLoaded) {
					seenPlayerLoaded = true;
					loadedMicros = rec.timeMicros();
					playerLoadedPacketMicros = rec.timeMicros();
					if (initialChunksReceived > 0) {
						replayLoadSettled = true;
					}
				}
			}
			case Protocol777.C2S_MOVE_PLAYER_POS -> {
				double x = r.readDouble();
				double y = r.readDouble();
				double z = r.readDouble();
				int flags = r.readUnsignedByte();
				localPlayerMotion = new WireReader.PosMoveRot(new WireReader.Vec3d(x, y, z), localPlayerMotion.vel(),
					localPlayerMotion.yRot(), localPlayerMotion.xRot());
				hasLocalPlayerPos = true;
				localOnGround = (flags & 1) != 0;
				localHorizontalCollision = (flags & 2) != 0;
			}
			case Protocol777.C2S_MOVE_PLAYER_POS_ROT -> {
				double x = r.readDouble();
				double y = r.readDouble();
				double z = r.readDouble();
				float yRot = r.readFloat();
				float xRot = r.readFloat();
				int flags = r.readUnsignedByte();
				localPlayerMotion = new WireReader.PosMoveRot(new WireReader.Vec3d(x, y, z), localPlayerMotion.vel(), yRot, xRot);
				hasLocalPlayerPos = true;
				hasLocalPlayerRot = true;
				localOnGround = (flags & 1) != 0;
				localHorizontalCollision = (flags & 2) != 0;
			}
			case Protocol777.C2S_MOVE_PLAYER_ROT -> {
				float yRot = r.readFloat();
				float xRot = r.readFloat();
				int flags = r.readUnsignedByte();
				localPlayerMotion = new WireReader.PosMoveRot(localPlayerMotion.pos(), localPlayerMotion.vel(), yRot, xRot);
				hasLocalPlayerRot = true;
				localOnGround = (flags & 1) != 0;
				localHorizontalCollision = (flags & 2) != 0;
			}
			case Protocol777.C2S_MOVE_PLAYER_STATUS_ONLY -> {
				int flags = r.readUnsignedByte();
				localOnGround = (flags & 1) != 0;
				localHorizontalCollision = (flags & 2) != 0;
			}
			case Protocol777.C2S_MOVE_VEHICLE -> lastC2SMoveVehicle = rec.data();
			case Protocol777.C2S_PLAYER_INPUT -> lastPlayerInput = rec.data();
			case Protocol777.C2S_PLAYER_ABILITIES -> lastC2SAbilities = rec.data();
			case Protocol777.C2S_PLAYER_COMMAND -> {
				r.readVarInt(); // entity id
				int action = r.readVarInt();
				r.readVarInt(); // data
				if (action == Protocol777.CMD_START_SPRINTING) {
					localSprinting = Boolean.TRUE;
				} else if (action == Protocol777.CMD_STOP_SPRINTING) {
					localSprinting = Boolean.FALSE;
				}
			}
			case Protocol777.C2S_PLAYER_ACTION -> handlePlayerAction(r.readVarInt(), rec);
			case Protocol777.C2S_PUNCH -> {
				if (openDig != null) {
					openDig.punched(rec.timeMicros());
				}
			}
			case Protocol777.C2S_CLIENT_TICK_END -> {
				if (openDig != null) {
					openDig.endTick();
				}
			}
			case Protocol777.C2S_CONTAINER_CLICK -> {
				int cid = r.readVarInt();
				if (cid == 0) {
					openPlayerInvClicksSinceClose++;
				}
				inventoryJournal.add(rec);
			}
			case Protocol777.C2S_CONTAINER_CLOSE -> {
				int cid = r.readVarInt();
				openContainers.remove(cid);
				if (cid == 0) {
					openPlayerInvClicksSinceClose = 0;
				}
				inventoryJournal.add(rec);
			}
			default -> {
				// All other validated C2S PLAY packets (ticks, attacks, placements, chat, keepalive, etc.)
				// have no durable client-only state outside S2C updates and the clip's preroll window.
			}
		}
	}

	private void handlePlayerAction(int action, Rec rec) {
		switch (action) {
			case Protocol777.ACTION_START_DESTROY -> openDig = new OpenDig(rec);
			case Protocol777.ACTION_ABORT_DESTROY, Protocol777.ACTION_STOP_DESTROY -> openDig = null;
			case Protocol777.ACTION_DROP_ALL, Protocol777.ACTION_DROP_ITEM -> {
				// The client removes the item itself and the server never confirms the slot.
				int slot = heldSlots.sentSlot();
				if (isHotbarSlot(slot)) {
					inventoryJournal.add(Rec.packet(false, Phase.PLAY, rec.timeMicros(), WireWriter.s2cSetHeldSlot(slot)));
				}
				inventoryJournal.add(rec);
			}
			default -> {
				// No durable client-only state.
			}
		}
	}

	private static boolean isHotbarSlot(int slot) {
		return slot >= 0 && slot < 9;
	}

	// ---- Specific S2C packet parsers -------------------------------------------------------------

	private void handleLogin(WireReader r, Rec rec) throws CutException {
		int playerId = r.readInt();
		resetPlayEra();
		seenLogin = true;
		loginPacket = rec;
		localPlayerId = playerId;
		localPlayerExtras = new EntityExtras();
		dimension = readLoginDimension(r);
	}

	private static String readLoginDimension(WireReader r) throws CutException {
		r.readBoolean(); // hardcore
		int levels = r.readVarInt();
		for (int i = 0; i < levels; i++) {
			r.readString(32767);
		}
		r.readVarInt(); // max players
		r.readVarInt(); // chunk radius
		r.readVarInt(); // simulation distance
		r.readBoolean(); // reduced debug info
		r.readBoolean(); // show death screen
		r.readBoolean(); // limited crafting
		return readSpawnDimension(r);
	}

	/** Leading fields of {@code CommonPlayerSpawnInfo}. */
	private static String readSpawnDimension(WireReader r) throws CutException {
		r.readVarInt(); // dimension type
		return r.readString(32767);
	}

	private void handleSetTime(WireReader r, Rec rec) throws CutException {
		long newGameTime = r.readLong();
		for (WorldClock clock : worldClocks.values()) {
			clock.advance(newGameTime - gameTime);
		}
		gameTime = newGameTime;
		int count = r.readVarInt();
		if (count < 0 || count > 1024) {
			throw new CutException("Implausible WorldClock map size " + count);
		}
		for (int i = 0; i < count; i++) {
			worldClocks.put(r.readVarInt(), new WorldClock(r.readVarLong(), r.readFloat(), r.readFloat()));
		}
		if (r.remaining() != 0) {
			throw new CutException("Unexpected trailing bytes (" + r.remaining() + ") in SetTime");
		}
		lastSetTime = rec;
		lastSetTimeMicros = rec.timeMicros();
	}

	private void handleRespawn(WireReader r, Rec rec) throws CutException {
		if (!seenLogin) {
			throw new CutException("Received Respawn before Login at " + rec.timeMicros() + " us");
		}
		// dataToKeep is the final byte of ClientboundRespawnPacket.
		byte[] data = rec.data();
		if (data.length < 2) {
			throw new CutException("Truncated Respawn packet at " + rec.timeMicros() + " us");
		}
		byte dataToKeep = data[data.length - 1];
		String newDimension = readSpawnDimension(r);
		if (!newDimension.equals(dimension)) {
			// A new client level starts dry, and the server only sends weather when it rains there.
			rainLevel = null;
			thunderLevel = null;
			dimension = newDimension;
		}
		// The respawn packet sets the game mode, and the new player has no cooldowns, flight or dig.
		gameEvents.remove(Protocol777.GAME_EVENT_CHANGE_GAME_MODE);
		cooldowns.clear();
		lastC2SAbilities = null;
		openDig = null;
		lastRespawn = rec;
		liveChunks.clear();
		liveEntities.clear();
		openContainers.clear();
		lastCamera = null;
		lastCombatKill = null;
		localSprinting = null;
		lastC2SMoveVehicle = null;
		if (localPlayerExtras != null) {
			localPlayerExtras.mobEffects.clear();
			localPlayerExtras.passengers = null;
			localPlayerExtras.leashDestId = 0;
			localPlayerExtras.leashPacket = null;
			if ((dataToKeep & 1) == 0) {
				localPlayerExtras.attributePackets.clear();
			}
			if ((dataToKeep & 2) == 0) {
				localPlayerExtras.entityDataPackets.clear();
			}
		}
	}

	private void handleChunksBiomes(WireReader r, Rec rec) throws CutException {
		int count = r.readVarInt();
		if (count < 0 || count > 65536) {
			throw new CutException("Implausible ChunksBiomes entry count " + count);
		}
		for (int i = 0; i < count; i++) {
			long packedPos = r.readLong();
			byte[] biomeBytes = r.readByteArray();
			ChunkState chunk = liveChunks.get(WireReader.chunkPosLongToKey(packedPos));
			if (chunk != null) {
				chunk.biomeData = new ChunkBiomeEntry(packedPos, biomeBytes);
			}
		}
		if (r.remaining() != 0) {
			throw new CutException("Unexpected trailing bytes (" + r.remaining() + ") in ChunksBiomes at " + rec.timeMicros() + " us");
		}
	}

	private void handleAddEntity(WireReader r, Rec rec) throws CutException {
		int eid = r.readVarInt();
		r.readUuid();
		r.readVarInt(); // entity type
		double x = r.readDouble();
		double y = r.readDouble();
		double z = r.readDouble();
		WireReader.Vec3d vel = r.readLpVec3();
		byte xRot = r.readByte();
		byte yRot = r.readByte();
		byte yHeadRot = r.readByte();
		r.readVarInt(); // data
		if (r.remaining() != 0) {
			throw new CutException("Unexpected trailing bytes (" + r.remaining() + ") in AddEntity at " + rec.timeMicros() + " us");
		}
		liveEntities.put(eid, new EntityState(eid, rec, new WireReader.Vec3d(x, y, z), vel,
			WireReader.unpackDegrees(yRot), WireReader.unpackDegrees(xRot), yHeadRot));
	}

	private void handleRemoveEntities(WireReader r) throws CutException {
		int count = r.readVarInt();
		if (count < 0 || count > 1_000_000) {
			throw new CutException("Implausible RemoveEntities count " + count);
		}
		for (int i = 0; i < count; i++) {
			int eid = r.readVarInt();
			liveEntities.remove(eid);
		}
	}

	private void handleMoveEntityPos(WireReader r, boolean hasRot) throws CutException {
		int eid = r.readVarInt();
		int props = r.readVarInt();
		boolean onGround = (props & 1) != 0;
		int stepCount = props >>> 1;
		EntityState entity = liveEntities.get(eid);
		if (stepCount > 0) {
			if (stepCount > r.remaining() / 7) {
				throw new CutException("Implausible VecDelta stepCount " + stepCount);
			}
			for (int i = 0; i < stepCount; i++) {
				r.readVarInt(); // ticks
				short xa = r.readShort();
				short ya = r.readShort();
				short za = r.readShort();
				if (entity != null) {
					entity.pos = WireReader.applyVecDelta(entity.pos, xa, ya, za);
				}
			}
		} else {
			short xa = r.readShort();
			short ya = r.readShort();
			short za = r.readShort();
			if (entity != null) {
				entity.pos = WireReader.applyVecDelta(entity.pos, xa, ya, za);
			}
		}
		byte yRot = 0;
		byte xRot = 0;
		if (hasRot) {
			yRot = r.readByte();
			xRot = r.readByte();
		}
		if (r.remaining() != 0) {
			throw new CutException("Unexpected trailing bytes (" + r.remaining() + ") in MoveEntity");
		}
		if (entity != null) {
			entity.onGround = onGround;
			if (hasRot) {
				entity.yRot = WireReader.unpackDegrees(yRot);
				entity.xRot = WireReader.unpackDegrees(xRot);
			}
			entity.motionDirty = true;
		}
	}

	private void handleMoveEntityRot(WireReader r) throws CutException {
		int eid = r.readVarInt();
		boolean onGround = r.readBoolean();
		byte yRot = r.readByte();
		byte xRot = r.readByte();
		if (r.remaining() != 0) {
			throw new CutException("Unexpected trailing bytes (" + r.remaining() + ") in MoveEntity.Rot");
		}
		EntityState entity = liveEntities.get(eid);
		if (entity != null) {
			entity.onGround = onGround;
			entity.yRot = WireReader.unpackDegrees(yRot);
			entity.xRot = WireReader.unpackDegrees(xRot);
			entity.motionDirty = true;
		}
	}

	private void handleEntityPositionSync(WireReader r) throws CutException {
		int eid = r.readVarInt();
		int pathType = r.readVarInt();
		WireReader.Vec3d endPos;
		if (pathType == 0) {
			endPos = new WireReader.Vec3d(r.readDouble(), r.readDouble(), r.readDouble());
		} else if (pathType == 1) {
			int steps = r.readVarInt();
			if (steps <= 0 || steps > 65536) {
				throw new CutException("Implausible PositionPath.Stepped count " + steps);
			}
			endPos = WireReader.Vec3d.ZERO;
			for (int i = 0; i < steps; i++) {
				endPos = new WireReader.Vec3d(r.readDouble(), r.readDouble(), r.readDouble());
				r.readVarInt(); // tickOffset
			}
		} else {
			throw new CutException("Unknown PositionPath type " + pathType);
		}
		float yRot = r.readFloat();
		float xRot = r.readFloat();
		boolean onGround = r.readBoolean();
		if (r.remaining() != 0) {
			throw new CutException("Unexpected trailing bytes (" + r.remaining() + ") in EntityPositionSync");
		}
		EntityState entity = liveEntities.get(eid);
		if (entity != null) {
			entity.pos = endPos;
			entity.yRot = yRot;
			entity.xRot = xRot;
			entity.onGround = onGround;
			entity.motionDirty = true;
		}
	}

	private void handleTeleportEntity(WireReader r) throws CutException {
		int eid = r.readVarInt();
		WireReader.PosMoveRot change = WireReader.PosMoveRot.read(r);
		int relMask = r.readInt();
		boolean onGround = r.readBoolean();
		if (r.remaining() != 0) {
			throw new CutException("Unexpected trailing bytes (" + r.remaining() + ") in TeleportEntity");
		}
		EntityState entity = liveEntities.get(eid);
		if (entity != null) {
			WireReader.PosMoveRot cur = new WireReader.PosMoveRot(entity.pos, entity.vel, entity.yRot, entity.xRot);
			WireReader.PosMoveRot next = WireReader.PosMoveRot.calculateAbsolute(cur, change, relMask);
			entity.pos = next.pos();
			entity.vel = next.vel();
			entity.yRot = next.yRot();
			entity.xRot = next.xRot();
			entity.onGround = onGround;
			entity.motionDirty = true;
		}
	}

	private void handleRotateHead(WireReader r) throws CutException {
		int eid = r.readVarInt();
		byte head = r.readByte();
		if (r.remaining() != 0) {
			throw new CutException("Unexpected trailing bytes (" + r.remaining() + ") in RotateHead");
		}
		EntityState entity = liveEntities.get(eid);
		if (entity != null) {
			entity.yHeadRot = head;
			entity.headRotDirty = true;
		}
	}

	private void handleSetEntityMotion(WireReader r) throws CutException {
		int eid = r.readVarInt();
		WireReader.Vec3d vel = r.readLpVec3();
		if (r.remaining() != 0) {
			throw new CutException("Unexpected trailing bytes (" + r.remaining() + ") in SetEntityMotion");
		}
		if (eid == localPlayerId) {
			localPlayerMotion = new WireReader.PosMoveRot(localPlayerMotion.pos(), vel,
				localPlayerMotion.yRot(), localPlayerMotion.xRot());
		} else {
			EntityState entity = liveEntities.get(eid);
			if (entity != null) {
				entity.vel = vel;
				entity.motionDirty = true;
			}
		}
	}

	private void handleSetPassengers(WireReader r) throws CutException {
		int vehicleId = r.readVarInt();
		int count = r.readVarInt();
		if (count < 0 || count > 65536) {
			throw new CutException("Implausible SetPassengers count " + count);
		}
		int[] passengers = new int[count];
		for (int i = 0; i < count; i++) {
			passengers[i] = r.readVarInt();
		}
		EntityExtras extras = extrasFor(vehicleId);
		if (extras != null) {
			extras.passengers = passengers;
		}
	}

	private void handleUpdateMobEffect(WireReader r, Rec rec) throws CutException {
		int eid = r.readVarInt();
		int effectId = r.readVarInt();
		int amplifier = r.readVarInt();
		int duration = r.readVarInt();
		byte flags = r.readByte();
		if (r.remaining() != 0) {
			throw new CutException("Unexpected trailing bytes (" + r.remaining() + ") in UpdateMobEffect");
		}
		EntityExtras extras = extrasFor(eid);
		if (extras != null) {
			extras.mobEffects.put(effectId, new TimedMobEffect(eid, effectId, amplifier, duration, flags, rec.timeMicros()));
		}
	}

	private void handlePlayerPosition(WireReader r) throws CutException {
		r.readVarInt(); // teleport id
		WireReader.PosMoveRot change = WireReader.PosMoveRot.read(r);
		int relMask = r.readInt();
		if (r.remaining() != 0) {
			throw new CutException("Unexpected trailing bytes (" + r.remaining() + ") in PlayerPosition");
		}
		localPlayerMotion = WireReader.PosMoveRot.calculateAbsolute(localPlayerMotion, change, relMask);
		hasLocalPlayerPos = true;
		hasLocalPlayerRot = true;
	}

	private void handlePlayerRotation(WireReader r) throws CutException {
		float yRot = r.readFloat();
		boolean relY = r.readBoolean();
		float xRot = r.readFloat();
		boolean relX = r.readBoolean();
		if (r.remaining() != 0) {
			throw new CutException("Unexpected trailing bytes (" + r.remaining() + ") in PlayerRotation");
		}
		float ny = relY ? localPlayerMotion.yRot() + yRot : yRot;
		float nx = Math.clamp(relX ? localPlayerMotion.xRot() + xRot : xRot, -90.0F, 90.0F);
		localPlayerMotion = new WireReader.PosMoveRot(localPlayerMotion.pos(), localPlayerMotion.vel(), ny, nx);
		hasLocalPlayerRot = true;
	}

	private void handleGameEvent(WireReader r, Rec rec) throws CutException {
		int eventId = r.readUnsignedByte();
		float param = r.readFloat();
		switch (eventId) {
			// As ClientPacketListener: start resets the level to 0, stop to 1, and level changes follow.
			case Protocol777.GAME_EVENT_START_RAINING -> rainLevel = 0.0F;
			case Protocol777.GAME_EVENT_STOP_RAINING -> rainLevel = 1.0F;
			case Protocol777.GAME_EVENT_RAIN_LEVEL_CHANGE -> rainLevel = param;
			case Protocol777.GAME_EVENT_THUNDER_LEVEL_CHANGE -> thunderLevel = param;
			case Protocol777.GAME_EVENT_CHANGE_GAME_MODE,
				 Protocol777.GAME_EVENT_IMMEDIATE_RESPAWN,
				 Protocol777.GAME_EVENT_LIMITED_CRAFTING ->
				gameEvents.put(eventId, rec);
			case Protocol777.GAME_EVENT_NO_RESPAWN_BLOCK,
				 Protocol777.GAME_EVENT_WIN_GAME,
				 Protocol777.GAME_EVENT_DEMO_EVENT,
				 Protocol777.GAME_EVENT_PLAY_ARROW_HIT_SOUND,
				 Protocol777.GAME_EVENT_PUFFER_FISH_STING,
				 Protocol777.GAME_EVENT_GUARDIAN_ELDER_EFFECT,
				 Protocol777.GAME_EVENT_LEVEL_CHUNKS_LOAD_START -> {
				// Transient game event.
			}
			default -> throw new CutException("Unknown GameEvent type " + eventId + " at " + rec.timeMicros() + " us");
		}
	}

	private void handleInitializeBorder(WireReader r, Rec rec) throws CutException {
		double cx = r.readDouble();
		double cz = r.readDouble();
		double oldSize = r.readDouble();
		double newSize = r.readDouble();
		long lerpMs = r.readVarLong();
		r.readVarInt(); // newAbsoluteMaxSize
		r.readVarInt(); // warningBlocks
		r.readVarInt(); // warningTime
		if (r.remaining() != 0) {
			throw new CutException("Unexpected trailing bytes (" + r.remaining() + ") in InitializeBorder");
		}
		border = new BorderState(rec, cx, cz, oldSize, newSize, lerpMs, rec.timeMicros());
	}

	private void handleBossEvent(WireReader r, Rec rec) throws CutException {
		UUID id = r.readUuid();
		int op = r.readVarInt();
		switch (op) {
			case Protocol777.BOSS_OP_ADD -> bossBars.put(id, new BossBarState(rec));
			case Protocol777.BOSS_OP_REMOVE -> bossBars.remove(id);
			case Protocol777.BOSS_OP_UPDATE_PROGRESS,
				 Protocol777.BOSS_OP_UPDATE_NAME,
				 Protocol777.BOSS_OP_UPDATE_STYLE,
				 Protocol777.BOSS_OP_UPDATE_PROPERTIES -> {
				BossBarState bar = bossBars.get(id);
				if (bar != null) {
					bar.updates.put(op, rec);
				}
			}
			default -> throw new CutException("Unknown BossEvent op " + op + " at " + rec.timeMicros() + " us");
		}
	}

	private @Nullable EntityExtras extrasFor(int entityId) {
		if (entityId == localPlayerId) {
			return localPlayerExtras;
		}
		EntityState e = liveEntities.get(entityId);
		return e == null ? null : e.extras;
	}

	private void resetPlayEra() {
		seenLogin = false;
		loginPacket = null;
		localPlayerId = Integer.MIN_VALUE;
		lastRespawn = null;
		activeTps = defaultTps;
		tickingFrozen = false;
		lastTickingState = null;
		lastSetTime = null;
		lastSetTimeMicros = 0;
		worldClocks.clear();
		gameTime = 0;
		dimension = "";
		rainLevel = null;
		thunderLevel = null;
		border = null;
		lastChunkCacheRadius = null;
		lastChunkCacheCenter = null;
		lastSimulationDistance = null;
		liveChunks.clear();
		liveEntities.clear();
		localPlayerExtras = null;
		localPlayerMotion = new WireReader.PosMoveRot(WireReader.Vec3d.ZERO, WireReader.Vec3d.ZERO, 0.0F, 0.0F);
		hasLocalPlayerPos = false;
		hasLocalPlayerRot = false;
		localOnGround = false;
		localHorizontalCollision = false;
		lastPlayerInput = null;
		localSprinting = null;
		lastC2SAbilities = null;
		lastC2SMoveVehicle = null;
		openDig = null;
		lastS2CAbilities = null;
		lastHealth = null;
		lastExperience = null;
		lastCamera = null;
		lastCombatKill = null;
		cooldowns.clear();
		lastOpLevelEvent = null;
		lastReducedDebugEvent = null;
		inventoryJournal.clear();
		openContainers.clear();
		openPlayerInvClicksSinceClose = 0;
		lastDifficulty = null;
		gameEvents.clear();
		gameRuleValues.clear();
		lastDefaultSpawn = null;
		lastServerData = null;
		lastCommands = null;
		lastUpdateRecipes = null;
		lastUpdateTags = null;
		recipeBookOps.clear();
		lastRecipeBookSettings = null;
		advancementUpdates.clear();
		lastAdvancementsTab = null;
		customPayloads.clear();
		playerInfoOps.clear();
		scoreboardOps.clear();
		scores.clear();
		bossBars.clear();
		mapItemData.clear();
		waypoints.clear();
		lastTabList = null;
		lastPostEffects = null;
		lastCustomReportDetails = null;
		lastServerLinks = null;
		resourcePackOps.clear();
		activeDialog = null;
	}

	// ---- Snapshot emission with TPS-crafted timemarks --------------------------------------------

	/**
	 * Materialized prefix ready to write into a standalone clip segment, with TPS-aligned timestamps.
	 *
	 * @param records       ordered prefix records ending at {@code keepStartNewMicros}
	 * @param loadedMicros  timestamp of the emitted {@code PlayerLoaded} packet
	 * @param keepStartNew  timestamp where the verbatim keep-window starts
	 * @param tps           active server TPS used for timemark crafting
	 */
	record SnapshotPrefix(List<Rec> records, long loadedMicros, long keepStartNew, double tps) {
	}

	/**
	 * Builds a complete, TPS-paced snapshot prefix representing the exact world/entity/player state
	 * at {@code origKeepStartMicros}.
	 */
	SnapshotPrefix buildSnapshotPrefix(long origKeepStartMicros, long origClipStartMicros, long pingMicros) throws CutException {
		if (!seenLogin || loginPacket == null) {
			throw new CutException("Cannot build state snapshot before Login packet");
		}
		if (!seenPlayerLoaded) {
			throw new CutException("Cannot build state snapshot before PlayerLoaded packet");
		}
		if (inBundle) {
			throw new CutException("Cannot build state snapshot inside an open S2C bundle");
		}
		if (liveChunks.isEmpty()) {
			throw new CutException("Cannot build state snapshot at " + origKeepStartMicros + " us: zero live chunks");
		}

		long tickMicros = Math.max(1L, Math.round(1_000_000.0 / activeTps));
		List<Rec> out = new ArrayList<>(Math.max(256, liveChunks.size() * 2 + liveEntities.size() * 4));

		// 1. Bootstrap LOGIN + CONFIGURATION at t = 0
		for (Rec r : loginPackets) {
			out.add(Rec.packet(false, Phase.LOGIN, 0L, r.data()));
		}
		for (Rec r : configPackets) {
			out.add(Rec.packet(false, Phase.CONFIGURATION, 0L, r.data()));
		}

		// 2. PLAY pre-load S2C world/entity/player snapshot at t = 0 (delivered immediately during LOADING)
		long preLoadTime = 0L;
		emitPlayS2C(out, preLoadTime, loginPacket);
		emitPlayS2C(out, preLoadTime, lastRespawn);
		emitPlayS2C(out, preLoadTime, lastTickingState);
		// Initial time for LOADING sky/lightmap; re-synced post-load at keepStartNew - pingMicros for tick-exact parity.
		if (lastSetTime != null) {
			out.add(setTimeAt(preLoadTime, lastSetTimeMicros, origKeepStartMicros));
		}
		emitPlayS2C(out, preLoadTime, lastDifficulty);
		for (Rec ge : gameEvents.values()) {
			emitPlayS2C(out, preLoadTime, ge);
		}
		emitWeather(out, preLoadTime);
		for (Rec gr : gameRuleValues) {
			emitPlayS2C(out, preLoadTime, gr);
		}
		emitPlayS2C(out, preLoadTime, lastDefaultSpawn);
		emitPlayS2C(out, preLoadTime, lastServerData);
		emitPlayS2C(out, preLoadTime, lastCommands);
		emitPlayS2C(out, preLoadTime, lastUpdateRecipes);
		emitPlayS2C(out, preLoadTime, lastUpdateTags);
		for (Rec rb : recipeBookOps) {
			emitPlayS2C(out, preLoadTime, rb);
		}
		emitPlayS2C(out, preLoadTime, lastRecipeBookSettings);
		for (Rec adv : advancementUpdates) {
			emitPlayS2C(out, preLoadTime, adv);
		}
		emitPlayS2C(out, preLoadTime, lastAdvancementsTab);
		for (Rec cp : customPayloads) {
			emitPlayS2C(out, preLoadTime, cp);
		}
		for (Rec pi : playerInfoOps) {
			emitPlayS2C(out, preLoadTime, pi);
		}
		for (Rec sb : scoreboardOps) {
			emitPlayS2C(out, preLoadTime, sb);
		}
		for (Rec sc : scores.values()) {
			emitPlayS2C(out, preLoadTime, sc);
		}
		for (BossBarState bar : bossBars.values()) {
			emitPlayS2C(out, preLoadTime, bar.addPacket);
			for (Rec upd : bar.updates.values()) {
				emitPlayS2C(out, preLoadTime, upd);
			}
		}
		for (Rec map : mapItemData) {
			emitPlayS2C(out, preLoadTime, map);
		}
		for (Rec wp : waypoints) {
			emitPlayS2C(out, preLoadTime, wp);
		}
		emitPlayS2C(out, preLoadTime, lastTabList);
		emitPlayS2C(out, preLoadTime, lastPostEffects);
		emitPlayS2C(out, preLoadTime, lastCustomReportDetails);
		emitPlayS2C(out, preLoadTime, lastServerLinks);
		for (Rec rp : resourcePackOps) {
			emitPlayS2C(out, preLoadTime, rp);
		}
		emitPlayS2C(out, preLoadTime, activeDialog);

		// Chunk cache center/radius + LEVEL_CHUNKS_LOAD_START MUST arrive before chunks so ClientChunkCache
		// accepts every chunk and LevelLoadTracker closes LevelLoadingScreen!
		emitPlayS2C(out, preLoadTime, lastChunkCacheRadius);
		emitPlayS2C(out, preLoadTime, lastSimulationDistance);
		emitPlayS2C(out, preLoadTime, lastChunkCacheCenter);
		out.add(Rec.packet(false, Phase.PLAY, preLoadTime,
			WireWriter.s2cGameEvent(Protocol777.GAME_EVENT_LEVEL_CHUNKS_LOAD_START, 0.0F)));

		// Surviving chunks + their updates
		List<ChunkBiomeEntry> liveBiomes = new ArrayList<>();
		for (ChunkState chunk : liveChunks.values()) {
			emitPlayS2C(out, preLoadTime, chunk.chunkPacket);
			for (Rec upd : chunk.updates) {
				emitPlayS2C(out, preLoadTime, upd);
			}
			for (Rec be : chunk.blockEntities.values()) {
				emitPlayS2C(out, preLoadTime, be);
			}
			for (Rec ev : chunk.blockEvents.values()) {
				emitPlayS2C(out, preLoadTime, ev);
			}
			if (chunk.biomeData != null) {
				liveBiomes.add(chunk.biomeData);
			}
		}
		if (!liveBiomes.isEmpty()) {
			out.add(Rec.packet(false, Phase.PLAY, preLoadTime, encodeChunksBiomes(liveBiomes)));
		}

		// Surviving entities + coalesced final position/rotation/velocity/headRot + metadata
		for (EntityState entity : liveEntities.values()) {
			emitPlayS2C(out, preLoadTime, entity.addPacket);
			if (entity.motionDirty) {
				out.add(Rec.packet(false, Phase.PLAY, preLoadTime,
					WireWriter.s2cTeleportEntity(entity.id, entity.pos, entity.vel, entity.yRot, entity.xRot, entity.onGround)));
			}
			if (entity.headRotDirty) {
				out.add(Rec.packet(false, Phase.PLAY, preLoadTime,
					WireWriter.s2cRotateHead(entity.id, entity.yHeadRot)));
			}
			emitPlayS2C(out, preLoadTime, entity.lastMinecartMove);
			emitPlayS2C(out, preLoadTime, entity.lastProjectilePower);
			emitEntityStaticExtras(out, preLoadTime, entity.extras);
		}

		// Entity relations (after all entities exist)
		for (EntityState entity : liveEntities.values()) {
			emitEntityRelations(out, preLoadTime, entity.id, entity.extras);
		}
		if (localPlayerExtras != null) {
			emitEntityRelations(out, preLoadTime, localPlayerId, localPlayerExtras);
		}

		// Local player state
		emitPlayS2C(out, preLoadTime, lastS2CAbilities);
		emitPlayS2C(out, preLoadTime, lastHealth);
		emitPlayS2C(out, preLoadTime, lastExperience);
		// The slot in use comes from the server so SlotPruner never drops it; a later unused switch follows below.
		int usedSlot = isHotbarSlot(heldSlots.usedSlot()) ? heldSlots.usedSlot() : heldSlots.sentSlot();
		emitHeldSlot(out, preLoadTime, usedSlot);
		emitPlayS2C(out, preLoadTime, lastOpLevelEvent);
		emitPlayS2C(out, preLoadTime, lastReducedDebugEvent);
		if (lastCamera != null) {
			emitPlayS2C(out, preLoadTime, lastCamera);
		}
		if (localPlayerExtras != null) {
			emitEntityStaticExtras(out, preLoadTime, localPlayerExtras);
		}
		emitPlayS2C(out, preLoadTime, lastCombatKill);

		// Inventory journal prefix: all S2C records before the first C2S inventory interaction run pre-load!
		int firstC2SInv = firstC2SIndex(inventoryJournal);
		for (Rec r : compactS2CInventoryRun(inventoryJournal, 0, firstC2SInv)) {
			emitPlayS2C(out, preLoadTime, r);
		}

		// Local player exact position & rotation right before PlayerLoaded
		if (hasLocalPlayerPos || hasLocalPlayerRot) {
			out.add(Rec.packet(false, Phase.PLAY, preLoadTime,
				WireWriter.s2cPlayerPosition(0, localPlayerMotion.pos(), localPlayerMotion.vel(),
					localPlayerMotion.yRot(), localPlayerMotion.xRot())));
		}

		// 3. Emit PlayerLoaded at tick 1 (TPS-based timemark)
		long tLoaded = tickMicros;
		out.add(Rec.packet(true, Phase.PLAY, tLoaded, WireWriter.c2sPlayerLoaded()));

		// 4. Post-load TPS-paced sync ticks (inventory clicks after last full sync + final C2S player state)
		long tCursor = tLoaded + tickMicros;
		long lastPostLoadS2C = -1;
		long s2cStepMicros = ceilMultiple(Math.max(tickMicros, pingMicros + tickMicros), tickMicros);

		if (firstC2SInv < inventoryJournal.size()) {
			int i = firstC2SInv;
			while (i < inventoryJournal.size()) {
				Rec r = inventoryJournal.get(i);
				if (r.c2s()) {
					out.add(Rec.packet(true, Phase.PLAY, tCursor, r.data()));
					out.add(Rec.packet(true, Phase.PLAY, tCursor, WireWriter.c2sClientTickEnd()));
					tCursor += tickMicros;
					i++;
				} else {
					int runEnd = i + 1;
					while (runEnd < inventoryJournal.size() && !inventoryJournal.get(runEnd).c2s()) {
						runEnd++;
					}
					for (Rec s2cRec : compactS2CInventoryRun(inventoryJournal, i, runEnd)) {
						out.add(Rec.packet(false, Phase.PLAY, tCursor, s2cRec.data()));
					}
					lastPostLoadS2C = tCursor;
					// Only need one ping+tick step after an entire S2C burst before any subsequent C2S click.
					if (runEnd < inventoryJournal.size()) {
						tCursor += s2cStepMicros;
					}
					i = runEnd;
				}
			}
			if (openPlayerInvClicksSinceClose > 0) {
				out.add(Rec.packet(true, Phase.PLAY, tCursor, WireWriter.c2sContainerClose(0)));
				out.add(Rec.packet(true, Phase.PLAY, tCursor, WireWriter.c2sClientTickEnd()));
				tCursor += tickMicros;
			}
		}
		if (isHotbarSlot(usedSlot) && movesHeldSlot(inventoryJournal)) {
			emitHeldSlot(out, tCursor, usedSlot);
			lastPostLoadS2C = tCursor;
			tCursor += s2cStepMicros;
		}

		// Final player C2S sync tick on exact TPS grid
		boolean emittedSyncC2S = false;
		if (heldSlots.undecided() && isHotbarSlot(heldSlots.sentSlot()) && heldSlots.sentSlot() != usedSlot) {
			out.add(Rec.packet(true, Phase.PLAY, tCursor, WireWriter.c2sSetCarriedItem(heldSlots.sentSlot())));
			emittedSyncC2S = true;
		}
		if (lastPlayerInput != null) {
			out.add(Rec.packet(true, Phase.PLAY, tCursor, lastPlayerInput));
			emittedSyncC2S = true;
		}
		if (localSprinting != null) {
			out.add(Rec.packet(true, Phase.PLAY, tCursor, WireWriter.c2sPlayerCommand(localPlayerId,
				localSprinting ? Protocol777.CMD_START_SPRINTING : Protocol777.CMD_STOP_SPRINTING)));
			emittedSyncC2S = true;
		}
		if (lastC2SAbilities != null) {
			out.add(Rec.packet(true, Phase.PLAY, tCursor, lastC2SAbilities));
			emittedSyncC2S = true;
		}
		if (hasLocalPlayerPos) {
			out.add(Rec.packet(true, Phase.PLAY, tCursor, WireWriter.c2sMovePlayerPosRot(
				localPlayerMotion.pos().x(), localPlayerMotion.pos().y(), localPlayerMotion.pos().z(),
				localPlayerMotion.yRot(), localPlayerMotion.xRot(), localOnGround, localHorizontalCollision)));
			emittedSyncC2S = true;
		}
		if (lastC2SMoveVehicle != null) {
			out.add(Rec.packet(true, Phase.PLAY, tCursor, lastC2SMoveVehicle));
			emittedSyncC2S = true;
		}
		if (emittedSyncC2S) {
			out.add(Rec.packet(true, Phase.PLAY, tCursor, WireWriter.c2sClientTickEnd()));
			tCursor += tickMicros;
		}

		if (openDig != null && origKeepStartMicros - openDig.lastPunchMicros <= STALE_DIG_MICROS) {
			tCursor = emitOpenDig(out, tCursor, tickMicros, openDig);
		}

		// 5. Align keepStartNew onto the exact original FramePacer grid (preserving phase mod alignUnit)
		long effectivePing = Math.max(0L, pingMicros);
		long minKeepStartNew = tCursor + effectivePing;
		if (lastPostLoadS2C >= 0) {
			minKeepStartNew = Math.max(minKeepStartNew, lastPostLoadS2C + s2cStepMicros);
		}
		long prerollActual = origClipStartMicros - origKeepStartMicros;
		long alignUnit = Math.abs(activeTps - 20.0) < 1e-6 ? 1_000_000L : tickMicros;
		long origPhase = Math.floorMod(origClipStartMicros - this.loadedMicros, alignUnit);
		long minClipStartNew = Math.max(minKeepStartNew + prerollActual, tLoaded + alignUnit);
		long minDelta = Math.max(0L, minClipStartNew - tLoaded - origPhase);
		long newClipStart = tLoaded + ceilMultiple(minDelta, alignUnit) + origPhase;
		long keepStartNew = newClipStart - prerollActual;

		// Emit tick-aged S2C state (SetTime, MobEffects, Cooldowns, WorldBorder) at keepStartNew - pingMicros
		// so RecordFeed.deliverS2C delivers them at exact replayMicros = keepStartNew with zero loading-tick drift.
		long tSyncS2C = Math.max(tCursor, keepStartNew - effectivePing);
		long syncTargetOrigMicros = origKeepStartMicros - effectivePing;
		boolean emittedTimedSync = false;

		// Fill any sub-second alignment ticks on the exact TPS cadence so TickSchedule has zero gap
		while (tCursor + tickMicros <= keepStartNew) {
			if (!emittedTimedSync && tCursor > tSyncS2C) {
				emitTimedSyncBurst(out, tSyncS2C, syncTargetOrigMicros);
				emittedTimedSync = true;
			}
			if (hasLocalPlayerPos) {
				out.add(Rec.packet(true, Phase.PLAY, tCursor, WireWriter.c2sMovePlayerPosRot(
					localPlayerMotion.pos().x(), localPlayerMotion.pos().y(), localPlayerMotion.pos().z(),
					localPlayerMotion.yRot(), localPlayerMotion.xRot(), localOnGround, localHorizontalCollision)));
			}
			out.add(Rec.packet(true, Phase.PLAY, tCursor, WireWriter.c2sClientTickEnd()));
			tCursor += tickMicros;
		}
		if (!emittedTimedSync) {
			emitTimedSyncBurst(out, tSyncS2C, syncTargetOrigMicros);
		}

		return new SnapshotPrefix(out, tLoaded, keepStartNew, activeTps);
	}

	private void emitTimedSyncBurst(List<Rec> out, long timeMicros, long targetOrigMicros) throws CutException {
		if (lastSetTime != null) {
			out.add(setTimeAt(timeMicros, Math.max(lastSetTimeMicros, this.loadedMicros), targetOrigMicros));
		}
		emitBorder(out, timeMicros, targetOrigMicros);
		for (EntityState entity : liveEntities.values()) {
			emitEntityTimedEffects(out, timeMicros, entity.extras, targetOrigMicros);
		}
		if (localPlayerExtras != null) {
			emitEntityTimedEffects(out, timeMicros, localPlayerExtras, targetOrigMicros);
		}
		for (TimedCooldown cd : cooldowns.values()) {
			long elapsedTicks = signedElapsedTicks(Math.max(cd.timeMicros, this.loadedMicros), targetOrigMicros);
			long rem = cd.durationTicks - elapsedTicks;
			if (rem > 0) {
				out.add(Rec.packet(false, Phase.PLAY, timeMicros,
					WireWriter.s2cCooldown(cd.group, (int) Math.min(Integer.MAX_VALUE, rem))));
			}
		}
	}

	private static void emitEntityStaticExtras(List<Rec> out, long timeMicros, EntityExtras extras) {
		for (Rec d : extras.entityDataPackets) {
			emitPlayS2C(out, timeMicros, d);
		}
		for (Rec eq : extras.equipmentPackets) {
			emitPlayS2C(out, timeMicros, eq);
		}
		for (Rec attr : extras.attributePackets) {
			emitPlayS2C(out, timeMicros, attr);
		}
	}

	private void emitEntityTimedEffects(List<Rec> out, long timeMicros, EntityExtras extras, long targetOrigMicros) {
		for (TimedMobEffect eff : extras.mobEffects.values()) {
			if (eff.duration == -1) {
				out.add(Rec.packet(false, Phase.PLAY, timeMicros,
					WireWriter.s2cUpdateMobEffect(eff.entityId, eff.effectId, eff.amplifier, -1, eff.flags)));
			} else {
				long elapsed = signedElapsedTicks(Math.max(eff.timeMicros, this.loadedMicros), targetOrigMicros);
				long rem = eff.duration - elapsed;
				if (rem > 0) {
					out.add(Rec.packet(false, Phase.PLAY, timeMicros,
						WireWriter.s2cUpdateMobEffect(eff.entityId, eff.effectId, eff.amplifier,
							(int) Math.min(Integer.MAX_VALUE, rem), eff.flags)));
				}
			}
		}
	}

	private void emitEntityRelations(List<Rec> out, long timeMicros, int entityId, EntityExtras extras) {
		if (extras.passengers != null && extras.passengers.length > 0) {
			int[] alive = Arrays.stream(extras.passengers)
				.filter(pid -> pid == localPlayerId || liveEntities.containsKey(pid))
				.toArray();
			if (alive.length > 0) {
				out.add(Rec.packet(false, Phase.PLAY, timeMicros, WireWriter.s2cSetPassengers(entityId, alive)));
			}
		}
		if (extras.leashPacket != null && (extras.leashDestId == localPlayerId || liveEntities.containsKey(extras.leashDestId))) {
			emitPlayS2C(out, timeMicros, extras.leashPacket);
		}
	}

	private void emitBorder(List<Rec> out, long timeMicros, long targetOrigMicros) {
		if (border == null) {
			return;
		}
		emitPlayS2C(out, timeMicros, border.initPacket);
		emitPlayS2C(out, timeMicros, border.centerPacket);
		if (border.hasExplicitSize || (border.initPacket != null && border.lerpTimeMs > 0)) {
			if (border.lerpTimeMs <= 0) {
				out.add(Rec.packet(false, Phase.PLAY, timeMicros, WireWriter.s2cSetBorderSize(border.newSize)));
			} else {
				long elapsedMs = Math.max(0L, (targetOrigMicros - border.lerpStartMicros) / 1000L);
				if (elapsedMs >= border.lerpTimeMs) {
					out.add(Rec.packet(false, Phase.PLAY, timeMicros, WireWriter.s2cSetBorderSize(border.newSize)));
				} else {
					double frac = (double) elapsedMs / (double) border.lerpTimeMs;
					double cur = border.oldSize + (border.newSize - border.oldSize) * frac;
					out.add(Rec.packet(false, Phase.PLAY, timeMicros,
						WireWriter.s2cSetBorderLerpSize(cur, border.newSize, border.lerpTimeMs - elapsedMs)));
				}
			}
		}
		emitPlayS2C(out, timeMicros, border.warningDelayPacket);
		emitPlayS2C(out, timeMicros, border.warningDistancePacket);
	}

	/** The game time and every world clock as the client had them at {@code targetMicros}. */
	private Rec setTimeAt(long timeMicros, long knownMicros, long targetMicros) {
		long elapsed = signedElapsedTicks(knownMicros, targetMicros);
		WireWriter w = new WireWriter()
			.writeVarInt(Protocol777.S2C_SET_TIME)
			.writeLong(Math.max(0L, gameTime + elapsed))
			.writeVarInt(worldClocks.size());
		for (Map.Entry<Integer, WorldClock> entry : worldClocks.entrySet()) {
			WorldClock clock = entry.getValue().copy();
			clock.advance(elapsed);
			w.writeVarInt(entry.getKey()).writeVarLong(clock.totalTicks).writeFloat(clock.partialTick).writeFloat(clock.rate);
		}
		return Rec.packet(false, Phase.PLAY, timeMicros, w.toByteArray());
	}

	private void emitWeather(List<Rec> out, long timeMicros) {
		if (rainLevel != null) {
			out.add(Rec.packet(false, Phase.PLAY, timeMicros,
				WireWriter.s2cGameEvent(Protocol777.GAME_EVENT_RAIN_LEVEL_CHANGE, rainLevel)));
		}
		if (thunderLevel != null) {
			out.add(Rec.packet(false, Phase.PLAY, timeMicros,
				WireWriter.s2cGameEvent(Protocol777.GAME_EVENT_THUNDER_LEVEL_CHANGE, thunderLevel)));
		}
	}

	private static void emitHeldSlot(List<Rec> out, long timeMicros, int slot) {
		if (isHotbarSlot(slot)) {
			out.add(Rec.packet(false, Phase.PLAY, timeMicros, WireWriter.s2cSetHeldSlot(slot)));
		}
	}

	private static boolean movesHeldSlot(List<Rec> journal) {
		return journal.stream().anyMatch(rec -> !rec.c2s() && rec.packetId() == Protocol777.S2C_SET_HELD_SLOT);
	}

	/** Starts the unfinished dig again and repeats its punches, so the cracks have grown as far. */
	private long emitOpenDig(List<Rec> out, long tCursor, long tickMicros, OpenDig dig) {
		out.add(Rec.packet(true, Phase.PLAY, tCursor, dig.start.data()));
		out.add(Rec.packet(true, Phase.PLAY, tCursor, WireWriter.c2sPunch()));
		out.add(Rec.packet(true, Phase.PLAY, tCursor, WireWriter.c2sClientTickEnd()));
		long time = tCursor + tickMicros;
		for (int i = 0; i < Math.min(dig.progressTicks, MAX_DIG_TICKS); i++) {
			out.add(Rec.packet(true, Phase.PLAY, time, WireWriter.c2sPunch()));
			out.add(Rec.packet(true, Phase.PLAY, time, WireWriter.c2sClientTickEnd()));
			time += tickMicros;
		}
		return time;
	}

	private static byte[] encodeChunksBiomes(List<ChunkBiomeEntry> entries) {
		WireWriter w = new WireWriter()
			.writeVarInt(Protocol777.S2C_CHUNKS_BIOMES)
			.writeVarInt(entries.size());
		for (ChunkBiomeEntry e : entries) {
			w.writeLong(e.packedChunkPos);
			w.writeVarInt(e.data.length);
			w.writeBytes(e.data);
		}
		return w.toByteArray();
	}

	private long signedElapsedTicks(long fromMicros, long toMicros) {
		if (tickingFrozen) {
			return 0L;
		}
		return Math.round((toMicros - fromMicros) * activeTps / 1_000_000.0);
	}

	private static void emitPlayS2C(List<Rec> out, long timeMicros, @Nullable Rec rec) {
		if (rec != null) {
			out.add(Rec.packet(false, Phase.PLAY, timeMicros, rec.data()));
		}
	}

	private static int firstC2SIndex(List<Rec> list) {
		for (int i = 0; i < list.size(); i++) {
			if (list.get(i).c2s()) {
				return i;
			}
		}
		return list.size();
	}

	/**
	 * Compacts a contiguous S2C inventory run by keeping only the latest overwrite for each
	 * {@code ContainerSetSlot(cid, slot)}, {@code SetPlayerInventory(slot)}, and {@code SetCursorItem}
	 * between barrier packets (open/close/full-content). Prevents multi-hour recordings with thousands
	 * of repeated slot updates from bloating snapshot prefixes or synthetic seek duration.
	 */
	private static List<Rec> compactS2CInventoryRun(List<Rec> journal, int start, int end) throws CutException {
		if (end - start <= 1) {
			return end > start ? List.of(journal.get(start)) : List.of();
		}
		boolean[] keep = new boolean[end - start];
		LinkedHashMap<Long, Integer> lastSlotIdx = new LinkedHashMap<>();
		int lastCursorIdx = -1;
		for (int i = start; i < end; i++) {
			Rec rec = journal.get(i);
			int rel = i - start;
			keep[rel] = true;
			WireReader r = new WireReader(rec.data());
			int pid = r.readVarInt();
			if (pid == Protocol777.S2C_CONTAINER_SET_SLOT) {
				int cid = r.readVarInt();
				r.readVarInt(); // stateId
				int slot = r.readShort();
				long key = (1L << 60) | (((long) cid & 0xFFFFFFFL) << 16) | (slot & 0xFFFFL);
				Integer prev = lastSlotIdx.put(key, rel);
				if (prev != null) {
					keep[prev] = false;
				}
			} else if (pid == Protocol777.S2C_SET_PLAYER_INVENTORY) {
				int slot = r.readVarInt();
				long key = (2L << 60) | (slot & 0xFFFFFFFFL);
				Integer prev = lastSlotIdx.put(key, rel);
				if (prev != null) {
					keep[prev] = false;
				}
			} else if (pid == Protocol777.S2C_SET_CURSOR_ITEM) {
				if (lastCursorIdx >= 0) {
					keep[lastCursorIdx] = false;
				}
				lastCursorIdx = rel;
			} else {
				// Open/close/full-content/data/merchant barrier: flush dedup windows cleanly.
				lastSlotIdx.clear();
				lastCursorIdx = -1;
			}
		}
		List<Rec> out = new ArrayList<>(end - start);
		for (int i = 0; i < keep.length; i++) {
			if (keep[i]) {
				out.add(journal.get(start + i));
			}
		}
		return out;
	}

	private static long ceilMultiple(long value, long unit) {
		if (value <= 0) {
			return 0;
		}
		return ((value + unit - 1) / unit) * unit;
	}

	// ---- Internal state records ------------------------------------------------------------------

	/** One entry of the client's {@code ClientClockManager}, with the same rounding. */
	private static final class WorldClock {
		long totalTicks;
		float partialTick;
		final float rate;

		WorldClock(long totalTicks, float partialTick, float rate) {
			this.totalTicks = totalTicks;
			this.partialTick = partialTick;
			this.rate = rate;
		}

		WorldClock copy() {
			return new WorldClock(totalTicks, partialTick, rate);
		}

		void advance(long gameTicks) {
			double ticks = partialTick + (double) gameTicks * rate;
			long whole = (long) Math.floor(ticks);
			partialTick = (float) (ticks - whole);
			totalTicks += whole;
		}
	}

	/** A block the player started to break and has neither finished nor let go of. */
	private static final class OpenDig {
		final Rec start;
		long lastPunchMicros;
		int progressTicks;
		private boolean punchedThisTick;
		private boolean startTick = true;

		OpenDig(Rec start) {
			this.start = start;
			this.lastPunchMicros = start.timeMicros();
		}

		void punched(long micros) {
			lastPunchMicros = micros;
			punchedThisTick = true;
		}

		void endTick() {
			if (punchedThisTick && !startTick) {
				progressTicks++;
			}
			punchedThisTick = false;
			startTick = false;
		}
	}

	private record BlockEventKey(long packedPos, int b0) {
	}

	private record ScoreKey(String owner, String objective) {
	}

	private record ChunkBiomeEntry(long packedChunkPos, byte[] data) {
	}

	private record TimedCooldown(String group, int durationTicks, long timeMicros) {
	}

	private record TimedMobEffect(int entityId, int effectId, int amplifier, int duration, byte flags, long timeMicros) {
	}

	private static final class ChunkState {
		final Rec chunkPacket;
		final List<Rec> updates = new ArrayList<>();
		final LinkedHashMap<Long, Rec> blockEntities = new LinkedHashMap<>();
		final LinkedHashMap<BlockEventKey, Rec> blockEvents = new LinkedHashMap<>();
		@Nullable ChunkBiomeEntry biomeData;

		ChunkState(Rec chunkPacket) {
			this.chunkPacket = chunkPacket;
		}
	}

	private static final class EntityExtras {
		final List<Rec> entityDataPackets = new ArrayList<>();
		final List<Rec> equipmentPackets = new ArrayList<>();
		final List<Rec> attributePackets = new ArrayList<>();
		final LinkedHashMap<Integer, TimedMobEffect> mobEffects = new LinkedHashMap<>();
		int @Nullable [] passengers;
		int leashDestId;
		@Nullable Rec leashPacket;
	}

	private static final class EntityState {
		final int id;
		final Rec addPacket;
		WireReader.Vec3d pos;
		WireReader.Vec3d vel;
		float yRot;
		float xRot;
		byte yHeadRot;
		boolean onGround;
		boolean motionDirty;
		boolean headRotDirty;
		@Nullable Rec lastMinecartMove;
		@Nullable Rec lastProjectilePower;
		final EntityExtras extras = new EntityExtras();

		EntityState(int id, Rec addPacket, WireReader.Vec3d pos, WireReader.Vec3d vel, float yRot, float xRot, byte yHeadRot) {
			this.id = id;
			this.addPacket = addPacket;
			this.pos = pos;
			this.vel = vel;
			this.yRot = yRot;
			this.xRot = xRot;
			this.yHeadRot = yHeadRot;
		}
	}

	private static final class OpenContainerState {
		final int containerId;
		final Rec openPacket;
		@Nullable Rec content;
		final List<Rec> slots = new ArrayList<>();
		final LinkedHashMap<Short, Rec> data = new LinkedHashMap<>();
		@Nullable Rec merchantOffers;

		OpenContainerState(int containerId, Rec openPacket) {
			this.containerId = containerId;
			this.openPacket = openPacket;
		}

		void setContent(Rec rec) {
			this.content = rec;
			this.slots.clear();
		}

		void appendTo(List<Rec> out) {
			out.add(openPacket);
			if (content != null) {
				out.add(content);
			}
			out.addAll(slots);
			out.addAll(data.values());
			if (merchantOffers != null) {
				out.add(merchantOffers);
			}
		}
	}

	private static final class BossBarState {
		final Rec addPacket;
		final LinkedHashMap<Integer, Rec> updates = new LinkedHashMap<>();

		BossBarState(Rec addPacket) {
			this.addPacket = addPacket;
		}
	}

	private static final class BorderState {
		final @Nullable Rec initPacket;
		@Nullable Rec centerPacket;
		@Nullable Rec warningDelayPacket;
		@Nullable Rec warningDistancePacket;
		double centerX;
		double centerZ;
		double oldSize;
		double newSize;
		long lerpTimeMs;
		long lerpStartMicros;
		boolean hasExplicitSize;

		BorderState(@Nullable Rec initPacket, double centerX, double centerZ, double oldSize, double newSize,
					long lerpTimeMs, long lerpStartMicros) {
			this.initPacket = initPacket;
			this.centerX = centerX;
			this.centerZ = centerZ;
			this.oldSize = oldSize;
			this.newSize = newSize;
			this.lerpTimeMs = lerpTimeMs;
			this.lerpStartMicros = lerpStartMicros;
		}

		static BorderState empty() {
			return new BorderState(null, 0, 0, 0, 0, 0, 0);
		}
	}
}
