package mod.kelvinlby.opencrafter.encoder.cut;

/**
 * Exhaustive Minecraft 26.3 (protocol 777) PLAY packet ID catalog.
 * Verified against {@code GameProtocols.CLIENTBOUND_TEMPLATE} and {@code SERVERBOUND_TEMPLATE}
 * in {@code Protocol777ParityTest}. Any packet ID outside these tables must fail fast.
 */
public final class Protocol777 {
	public static final int PROTOCOL_VERSION = 777;

	// ---- Clientbound (S2C) PLAY packet IDs (0..143) ----------------------------------------------
	public static final int S2C_BUNDLE_DELIMITER = 0;
	public static final int S2C_ADD_ENTITY = 1;
	public static final int S2C_ANIMATE = 2;
	public static final int S2C_AWARD_STATS = 3;
	public static final int S2C_BLOCK_CHANGED_ACK = 4;
	public static final int S2C_BLOCK_DESTRUCTION = 5;
	public static final int S2C_BLOCK_ENTITY_DATA = 6;
	public static final int S2C_BLOCK_EVENT = 7;
	public static final int S2C_BLOCK_UPDATE = 8;
	public static final int S2C_BOSS_EVENT = 9;
	public static final int S2C_CHANGE_DIFFICULTY = 10;
	public static final int S2C_CHUNK_BATCH_FINISHED = 11;
	public static final int S2C_CHUNK_BATCH_START = 12;
	public static final int S2C_CHUNKS_BIOMES = 13;
	public static final int S2C_CLEAR_TITLES = 14;
	public static final int S2C_COMMAND_SUGGESTIONS = 15;
	public static final int S2C_COMMANDS = 16;
	public static final int S2C_CONTAINER_CLOSE = 17;
	public static final int S2C_CONTAINER_SET_CONTENT = 18;
	public static final int S2C_CONTAINER_SET_DATA = 19;
	public static final int S2C_CONTAINER_SET_SLOT = 20;
	public static final int S2C_COOKIE_REQUEST = 21;
	public static final int S2C_COOLDOWN = 22;
	public static final int S2C_CUSTOM_CHAT_COMPLETIONS = 23;
	public static final int S2C_CUSTOM_PAYLOAD = 24;
	public static final int S2C_DAMAGE_EVENT = 25;
	public static final int S2C_DEBUG_BLOCK_VALUE = 26;
	public static final int S2C_DEBUG_CHUNK_VALUE = 27;
	public static final int S2C_DEBUG_ENTITY_VALUE = 28;
	public static final int S2C_DEBUG_EVENT = 29;
	public static final int S2C_DEBUG_SAMPLE = 30;
	public static final int S2C_DELETE_CHAT = 31;
	public static final int S2C_DISCONNECT = 32;
	public static final int S2C_DISGUISED_CHAT = 33;
	public static final int S2C_ENTITY_EVENT = 34;
	public static final int S2C_ENTITY_POSITION_SYNC = 35;
	public static final int S2C_EXPLODE = 36;
	public static final int S2C_ADD_TRANSIENT_BLOCK = 37;
	public static final int S2C_FORGET_LEVEL_CHUNK = 38;
	public static final int S2C_GAME_EVENT = 39;
	public static final int S2C_GAME_RULE_VALUES = 40;
	public static final int S2C_GAME_TEST_HIGHLIGHT_POS = 41;
	public static final int S2C_MOUNT_SCREEN_OPEN = 42;
	public static final int S2C_HURT_ANIMATION = 43;
	public static final int S2C_INITIALIZE_BORDER = 44;
	public static final int S2C_KEEP_ALIVE = 45;
	public static final int S2C_LEVEL_CHUNK_WITH_LIGHT = 46;
	public static final int S2C_LEVEL_EVENT = 47;
	public static final int S2C_LEVEL_PARTICLES = 48;
	public static final int S2C_LIGHT_UPDATE = 49;
	public static final int S2C_LOGIN = 50;
	public static final int S2C_LOW_DISK_SPACE_WARNING = 51;
	public static final int S2C_MAP_ITEM_DATA = 52;
	public static final int S2C_MERCHANT_OFFERS = 53;
	public static final int S2C_MOVE_ENTITY_POS = 54;
	public static final int S2C_MOVE_ENTITY_POS_ROT = 55;
	public static final int S2C_MOVE_MINECART_ALONG_TRACK = 56;
	public static final int S2C_MOVE_ENTITY_ROT = 57;
	public static final int S2C_MOVE_VEHICLE = 58;
	public static final int S2C_OPEN_BOOK = 59;
	public static final int S2C_OPEN_SCREEN = 60;
	public static final int S2C_OPEN_SIGN_EDITOR = 61;
	public static final int S2C_PING = 62;
	public static final int S2C_PONG_RESPONSE = 63;
	public static final int S2C_PLACE_GHOST_RECIPE = 64;
	public static final int S2C_PLAYER_ABILITIES = 65;
	public static final int S2C_PLAYER_CHAT = 66;
	public static final int S2C_PLAYER_COMBAT_END = 67;
	public static final int S2C_PLAYER_COMBAT_ENTER = 68;
	public static final int S2C_PLAYER_COMBAT_KILL = 69;
	public static final int S2C_PLAYER_INFO_REMOVE = 70;
	public static final int S2C_PLAYER_INFO_UPDATE = 71;
	public static final int S2C_PLAYER_LOOK_AT = 72;
	public static final int S2C_PLAYER_POSITION = 73;
	public static final int S2C_PLAYER_ROTATION = 74;
	public static final int S2C_RECIPE_BOOK_ADD = 75;
	public static final int S2C_RECIPE_BOOK_REMOVE = 76;
	public static final int S2C_RECIPE_BOOK_SETTINGS = 77;
	public static final int S2C_REMOVE_ENTITIES = 78;
	public static final int S2C_REMOVE_MOB_EFFECT = 79;
	public static final int S2C_RESET_SCORE = 80;
	public static final int S2C_RESOURCE_PACK_POP = 81;
	public static final int S2C_RESOURCE_PACK_PUSH = 82;
	public static final int S2C_POST_EFFECTS = 83;
	public static final int S2C_RESPAWN = 84;
	public static final int S2C_ROTATE_HEAD = 85;
	public static final int S2C_SECTION_BLOCKS_UPDATE = 86;
	public static final int S2C_SELECT_ADVANCEMENTS_TAB = 87;
	public static final int S2C_SERVER_DATA = 88;
	public static final int S2C_SET_ACTION_BAR_TEXT = 89;
	public static final int S2C_SET_BORDER_CENTER = 90;
	public static final int S2C_SET_BORDER_LERP_SIZE = 91;
	public static final int S2C_SET_BORDER_SIZE = 92;
	public static final int S2C_SET_BORDER_WARNING_DELAY = 93;
	public static final int S2C_SET_BORDER_WARNING_DISTANCE = 94;
	public static final int S2C_SET_CAMERA = 95;
	public static final int S2C_SET_CHUNK_CACHE_CENTER = 96;
	public static final int S2C_SET_CHUNK_CACHE_RADIUS = 97;
	public static final int S2C_SET_CURSOR_ITEM = 98;
	public static final int S2C_SET_DEFAULT_SPAWN_POSITION = 99;
	public static final int S2C_SET_DISPLAY_OBJECTIVE = 100;
	public static final int S2C_SET_ENTITY_DATA = 101;
	public static final int S2C_SET_ENTITY_LINK = 102;
	public static final int S2C_SET_ENTITY_MOTION = 103;
	public static final int S2C_SET_EQUIPMENT = 104;
	public static final int S2C_SET_EXPERIENCE = 105;
	public static final int S2C_SET_HEALTH = 106;
	public static final int S2C_SET_HELD_SLOT = 107;
	public static final int S2C_SET_OBJECTIVE = 108;
	public static final int S2C_SET_PASSENGERS = 109;
	public static final int S2C_SET_PLAYER_INVENTORY = 110;
	public static final int S2C_SET_PLAYER_TEAM = 111;
	public static final int S2C_SET_SCORE = 112;
	public static final int S2C_SET_SIMULATION_DISTANCE = 113;
	public static final int S2C_SET_SUBTITLE_TEXT = 114;
	public static final int S2C_SET_TIME = 115;
	public static final int S2C_SET_TITLE_TEXT = 116;
	public static final int S2C_SET_TITLES_ANIMATION = 117;
	public static final int S2C_SOUND_ENTITY = 118;
	public static final int S2C_SOUND = 119;
	public static final int S2C_START_CONFIGURATION = 120;
	public static final int S2C_STOP_SOUND = 121;
	public static final int S2C_STORE_COOKIE = 122;
	public static final int S2C_SWING_ANIMATION = 123;
	public static final int S2C_SYSTEM_CHAT = 124;
	public static final int S2C_TAB_LIST = 125;
	public static final int S2C_TAG_QUERY = 126;
	public static final int S2C_TAKE_ITEM_ENTITY = 127;
	public static final int S2C_TELEPORT_ENTITY = 128;
	public static final int S2C_TEST_INSTANCE_BLOCK_STATUS = 129;
	public static final int S2C_TICKING_STATE = 130;
	public static final int S2C_TICKING_STEP = 131;
	public static final int S2C_TRANSFER = 132;
	public static final int S2C_UPDATE_ADVANCEMENTS = 133;
	public static final int S2C_UPDATE_ATTRIBUTES = 134;
	public static final int S2C_UPDATE_MOB_EFFECT = 135;
	public static final int S2C_UPDATE_RECIPES = 136;
	public static final int S2C_UPDATE_TAGS = 137;
	public static final int S2C_PROJECTILE_POWER = 138;
	public static final int S2C_CUSTOM_REPORT_DETAILS = 139;
	public static final int S2C_SERVER_LINKS = 140;
	public static final int S2C_WAYPOINT = 141;
	public static final int S2C_CLEAR_DIALOG = 142;
	public static final int S2C_SHOW_DIALOG = 143;
	public static final int S2C_PLAY_COUNT = 144;

	// ---- Serverbound (C2S) PLAY packet IDs (0..68) -----------------------------------------------
	public static final int C2S_ACCEPT_TELEPORTATION = 0;
	public static final int C2S_ATTACK = 1;
	public static final int C2S_BLOCK_ENTITY_TAG_QUERY = 2;
	public static final int C2S_BUNDLE_ITEM_SELECTED = 3;
	public static final int C2S_CHANGE_DIFFICULTY = 4;
	public static final int C2S_CHANGE_GAME_MODE = 5;
	public static final int C2S_CHAT_ACK = 6;
	public static final int C2S_CHAT_COMMAND = 7;
	public static final int C2S_CHAT_COMMAND_SIGNED = 8;
	public static final int C2S_CHAT = 9;
	public static final int C2S_CHAT_SESSION_UPDATE = 10;
	public static final int C2S_CHUNK_BATCH_RECEIVED = 11;
	public static final int C2S_CLIENT_COMMAND = 12;
	public static final int C2S_CLIENT_TICK_END = 13;
	public static final int C2S_CLIENT_INFORMATION = 14;
	public static final int C2S_COMMAND_SUGGESTION = 15;
	public static final int C2S_CONFIGURATION_ACKNOWLEDGED = 16;
	public static final int C2S_CONTAINER_BUTTON_CLICK = 17;
	public static final int C2S_CONTAINER_CLICK = 18;
	public static final int C2S_CONTAINER_CLOSE = 19;
	public static final int C2S_CONTAINER_SLOT_STATE_CHANGED = 20;
	public static final int C2S_COOKIE_RESPONSE = 21;
	public static final int C2S_CUSTOM_PAYLOAD = 22;
	public static final int C2S_DEBUG_SUBSCRIPTION_REQUEST = 23;
	public static final int C2S_EDIT_BOOK = 24;
	public static final int C2S_ENTITY_TAG_QUERY = 25;
	public static final int C2S_INTERACT = 26;
	public static final int C2S_JIGSAW_GENERATE = 27;
	public static final int C2S_KEEP_ALIVE = 28;
	public static final int C2S_LOCK_DIFFICULTY = 29;
	public static final int C2S_MOVE_PLAYER_POS = 30;
	public static final int C2S_MOVE_PLAYER_POS_ROT = 31;
	public static final int C2S_MOVE_PLAYER_ROT = 32;
	public static final int C2S_MOVE_PLAYER_STATUS_ONLY = 33;
	public static final int C2S_MOVE_VEHICLE = 34;
	public static final int C2S_PADDLE_BOAT = 35;
	public static final int C2S_PICK_ITEM_FROM_BLOCK = 36;
	public static final int C2S_PICK_ITEM_FROM_ENTITY = 37;
	public static final int C2S_PING_REQUEST = 38;
	public static final int C2S_PLACE_RECIPE = 39;
	public static final int C2S_PLAYER_ABILITIES = 40;
	public static final int C2S_PLAYER_ACTION = 41;
	public static final int C2S_PLAYER_COMMAND = 42;
	public static final int C2S_PLAYER_INPUT = 43;
	public static final int C2S_PLAYER_LOADED = 44;
	public static final int C2S_PONG = 45;
	public static final int C2S_PUNCH = 46;
	public static final int C2S_RECIPE_BOOK_CHANGE_SETTINGS = 47;
	public static final int C2S_RECIPE_BOOK_SEEN_RECIPE = 48;
	public static final int C2S_RENAME_ITEM = 49;
	public static final int C2S_RESOURCE_PACK = 50;
	public static final int C2S_SEEN_ADVANCEMENTS = 51;
	public static final int C2S_SELECT_TRADE = 52;
	public static final int C2S_SET_BEACON = 53;
	public static final int C2S_SET_CARRIED_ITEM = 54;
	public static final int C2S_SET_COMMAND_BLOCK = 55;
	public static final int C2S_SET_COMMAND_MINECART = 56;
	public static final int C2S_SET_CREATIVE_MODE_SLOT = 57;
	public static final int C2S_SET_GAME_RULE = 58;
	public static final int C2S_SET_JIGSAW_BLOCK = 59;
	public static final int C2S_SET_STRUCTURE_BLOCK = 60;
	public static final int C2S_SET_TEST_BLOCK = 61;
	public static final int C2S_SIGN_UPDATE = 62;
	public static final int C2S_SPECTATOR_ACTION = 63;
	public static final int C2S_TELEPORT_TO_ENTITY = 64;
	public static final int C2S_TEST_INSTANCE_BLOCK_ACTION = 65;
	public static final int C2S_USE_ITEM_ON = 66;
	public static final int C2S_USE_ITEM = 67;
	public static final int C2S_CUSTOM_CLICK_ACTION = 68;
	public static final int C2S_PLAY_COUNT = 69;

	// ---- Relative bitmask bits (net.minecraft.world.entity.Relative) -----------------------------
	public static final int REL_X = 1 << 0;
	public static final int REL_Y = 1 << 1;
	public static final int REL_Z = 1 << 2;
	public static final int REL_Y_ROT = 1 << 3;
	public static final int REL_X_ROT = 1 << 4;
	public static final int REL_DELTA_X = 1 << 5;
	public static final int REL_DELTA_Y = 1 << 6;
	public static final int REL_DELTA_Z = 1 << 7;
	public static final int REL_ROTATE_DELTA = 1 << 8;

	// ---- GameEvent types (ClientboundGameEventPacket) --------------------------------------------
	public static final int GAME_EVENT_NO_RESPAWN_BLOCK = 0;
	public static final int GAME_EVENT_START_RAINING = 1;
	public static final int GAME_EVENT_STOP_RAINING = 2;
	public static final int GAME_EVENT_CHANGE_GAME_MODE = 3;
	public static final int GAME_EVENT_WIN_GAME = 4;
	public static final int GAME_EVENT_DEMO_EVENT = 5;
	public static final int GAME_EVENT_PLAY_ARROW_HIT_SOUND = 6;
	public static final int GAME_EVENT_RAIN_LEVEL_CHANGE = 7;
	public static final int GAME_EVENT_THUNDER_LEVEL_CHANGE = 8;
	public static final int GAME_EVENT_PUFFER_FISH_STING = 9;
	public static final int GAME_EVENT_GUARDIAN_ELDER_EFFECT = 10;
	public static final int GAME_EVENT_IMMEDIATE_RESPAWN = 11;
	public static final int GAME_EVENT_LIMITED_CRAFTING = 12;
	public static final int GAME_EVENT_LEVEL_CHUNKS_LOAD_START = 13;

	// ---- BossEvent operations --------------------------------------------------------------------
	public static final int BOSS_OP_ADD = 0;
	public static final int BOSS_OP_REMOVE = 1;
	public static final int BOSS_OP_UPDATE_PROGRESS = 2;
	public static final int BOSS_OP_UPDATE_NAME = 3;
	public static final int BOSS_OP_UPDATE_STYLE = 4;
	public static final int BOSS_OP_UPDATE_PROPERTIES = 5;

	// ---- ServerboundPlayerCommandPacket.Action ordinals ------------------------------------------
	public static final int CMD_STOP_SLEEPING = 0;
	public static final int CMD_START_SPRINTING = 1;
	public static final int CMD_STOP_SPRINTING = 2;
	public static final int CMD_START_RIDING_JUMP = 3;
	public static final int CMD_STOP_RIDING_JUMP = 4;
	public static final int CMD_OPEN_INVENTORY = 5;
	public static final int CMD_START_FALL_FLYING = 6;

	// ---- ServerboundPlayerActionPacket.Action ordinals -------------------------------------------
	public static final int ACTION_START_DESTROY = 0;
	public static final int ACTION_CHANGE_DESTROY_DIRECTION = 1;
	public static final int ACTION_ABORT_DESTROY = 2;
	public static final int ACTION_STOP_DESTROY = 3;
	public static final int ACTION_DROP_ALL = 4;
	public static final int ACTION_DROP_ITEM = 5;
	public static final int ACTION_RELEASE_USE = 6;
	public static final int ACTION_SWAP_OFFHAND = 7;
	public static final int ACTION_STAB = 8;

	private Protocol777() {
	}

	public static boolean isKnownS2CPlay(int id) {
		return id >= 0 && id < S2C_PLAY_COUNT;
	}

	public static boolean isKnownC2SPlay(int id) {
		return id >= 0 && id < C2S_PLAY_COUNT;
	}
}
