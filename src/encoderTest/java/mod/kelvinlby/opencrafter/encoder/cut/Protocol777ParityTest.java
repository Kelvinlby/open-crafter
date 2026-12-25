package mod.kelvinlby.opencrafter.encoder.cut;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import mod.kelvinlby.opencrafter.encoder.format.VarInts;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.SectionPos;
import net.minecraft.server.Bootstrap;
import org.junit.jupiter.api.BeforeAll;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.LpVec3;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.protocol.PacketType;
import net.minecraft.network.protocol.common.CommonPacketTypes;
import net.minecraft.network.protocol.cookie.CookiePacketTypes;
import net.minecraft.network.protocol.game.ClientboundCooldownPacket;
import net.minecraft.network.protocol.game.ClientboundEntityPositionSyncPacket;
import net.minecraft.network.protocol.game.ClientboundForgetLevelChunkPacket;
import net.minecraft.network.protocol.game.ClientboundGameEventPacket;
import net.minecraft.network.protocol.game.ClientboundMoveEntityPacket;
import net.minecraft.network.protocol.game.ClientboundPlayerPositionPacket;
import net.minecraft.network.protocol.game.ClientboundRotateHeadPacket;
import net.minecraft.network.protocol.game.ClientboundSetBorderLerpSizePacket;
import net.minecraft.network.protocol.game.ClientboundSetBorderSizePacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityMotionPacket;
import net.minecraft.network.protocol.game.ClientboundSetHeldSlotPacket;
import net.minecraft.network.protocol.game.ClientboundSetPassengersPacket;
import net.minecraft.network.protocol.game.ClientboundTeleportEntityPacket;
import net.minecraft.network.protocol.game.GamePacketTypes;
import net.minecraft.network.protocol.game.GameProtocols;
import net.minecraft.network.protocol.game.ServerboundClientTickEndPacket;
import net.minecraft.network.protocol.game.ServerboundContainerClosePacket;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerCommandPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerLoadedPacket;
import net.minecraft.network.protocol.game.ServerboundSetCarriedItemPacket;
import net.minecraft.network.protocol.game.VecDelta;
import net.minecraft.network.protocol.game.VecDeltaCodec;
import net.minecraft.network.protocol.ping.PingPacketTypes;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.PositionMoveRotation;
import net.minecraft.world.entity.PositionPath;
import net.minecraft.world.entity.PositionStep;
import net.minecraft.world.entity.Relative;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;

import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies that every packet ID in {@link Protocol777} and every binary encoder/decoder in
 * {@link WireReader} / {@link WireWriter} matches Minecraft 26.3's real {@code GameProtocols}
 * codecs bit-for-bit.
 */
class Protocol777ParityTest {

	@BeforeAll
	static void bootstrapMinecraft() {
		SharedConstants.tryDetectVersion();
		Bootstrap.bootStrap();
	}

	@Test
	void everyPlayPacketIdMatchesMinecraft26_3() {
		Map<PacketType<?>, Integer> s2c = new HashMap<>();
		GameProtocols.CLIENTBOUND_TEMPLATE.details().listPackets(s2c::put);
		assertEquals(Protocol777.S2C_PLAY_COUNT, s2c.size(), "S2C PLAY packet count changed in MC 26.3");

		assertEquals(s2c.get(GamePacketTypes.CLIENTBOUND_BUNDLE_DELIMITER), Protocol777.S2C_BUNDLE_DELIMITER);
		assertEquals(s2c.get(GamePacketTypes.CLIENTBOUND_ADD_ENTITY), Protocol777.S2C_ADD_ENTITY);
		assertEquals(s2c.get(GamePacketTypes.CLIENTBOUND_ANIMATE), Protocol777.S2C_ANIMATE);
		assertEquals(s2c.get(GamePacketTypes.CLIENTBOUND_BLOCK_ENTITY_DATA), Protocol777.S2C_BLOCK_ENTITY_DATA);
		assertEquals(s2c.get(GamePacketTypes.CLIENTBOUND_BLOCK_EVENT), Protocol777.S2C_BLOCK_EVENT);
		assertEquals(s2c.get(GamePacketTypes.CLIENTBOUND_BLOCK_UPDATE), Protocol777.S2C_BLOCK_UPDATE);
		assertEquals(s2c.get(GamePacketTypes.CLIENTBOUND_BOSS_EVENT), Protocol777.S2C_BOSS_EVENT);
		assertEquals(s2c.get(GamePacketTypes.CLIENTBOUND_CHANGE_DIFFICULTY), Protocol777.S2C_CHANGE_DIFFICULTY);
		assertEquals(s2c.get(GamePacketTypes.CLIENTBOUND_CHUNKS_BIOMES), Protocol777.S2C_CHUNKS_BIOMES);
		assertEquals(s2c.get(GamePacketTypes.CLIENTBOUND_CONTAINER_CLOSE), Protocol777.S2C_CONTAINER_CLOSE);
		assertEquals(s2c.get(GamePacketTypes.CLIENTBOUND_CONTAINER_SET_CONTENT), Protocol777.S2C_CONTAINER_SET_CONTENT);
		assertEquals(s2c.get(GamePacketTypes.CLIENTBOUND_CONTAINER_SET_DATA), Protocol777.S2C_CONTAINER_SET_DATA);
		assertEquals(s2c.get(GamePacketTypes.CLIENTBOUND_CONTAINER_SET_SLOT), Protocol777.S2C_CONTAINER_SET_SLOT);
		assertEquals(s2c.get(CookiePacketTypes.CLIENTBOUND_COOKIE_REQUEST), Protocol777.S2C_COOKIE_REQUEST);
		assertEquals(s2c.get(GamePacketTypes.CLIENTBOUND_COOLDOWN), Protocol777.S2C_COOLDOWN);
		assertEquals(s2c.get(CommonPacketTypes.CLIENTBOUND_CUSTOM_PAYLOAD), Protocol777.S2C_CUSTOM_PAYLOAD);
		assertEquals(s2c.get(GamePacketTypes.CLIENTBOUND_ENTITY_EVENT), Protocol777.S2C_ENTITY_EVENT);
		assertEquals(s2c.get(GamePacketTypes.CLIENTBOUND_ENTITY_POSITION_SYNC), Protocol777.S2C_ENTITY_POSITION_SYNC);
		assertEquals(s2c.get(GamePacketTypes.CLIENTBOUND_EXPLODE), Protocol777.S2C_EXPLODE);
		assertEquals(s2c.get(GamePacketTypes.CLIENTBOUND_ADD_TRANSIENT_BLOCK), Protocol777.S2C_ADD_TRANSIENT_BLOCK);
		assertEquals(s2c.get(GamePacketTypes.CLIENTBOUND_FORGET_LEVEL_CHUNK), Protocol777.S2C_FORGET_LEVEL_CHUNK);
		assertEquals(s2c.get(GamePacketTypes.CLIENTBOUND_GAME_EVENT), Protocol777.S2C_GAME_EVENT);
		assertEquals(s2c.get(GamePacketTypes.CLIENTBOUND_INITIALIZE_BORDER), Protocol777.S2C_INITIALIZE_BORDER);
		assertEquals(s2c.get(CommonPacketTypes.CLIENTBOUND_KEEP_ALIVE), Protocol777.S2C_KEEP_ALIVE);
		assertEquals(s2c.get(GamePacketTypes.CLIENTBOUND_LEVEL_CHUNK_WITH_LIGHT), Protocol777.S2C_LEVEL_CHUNK_WITH_LIGHT);
		assertEquals(s2c.get(GamePacketTypes.CLIENTBOUND_LIGHT_UPDATE), Protocol777.S2C_LIGHT_UPDATE);
		assertEquals(s2c.get(GamePacketTypes.CLIENTBOUND_LOGIN), Protocol777.S2C_LOGIN);
		assertEquals(s2c.get(GamePacketTypes.CLIENTBOUND_MOVE_ENTITY_POS), Protocol777.S2C_MOVE_ENTITY_POS);
		assertEquals(s2c.get(GamePacketTypes.CLIENTBOUND_MOVE_ENTITY_POS_ROT), Protocol777.S2C_MOVE_ENTITY_POS_ROT);
		assertEquals(s2c.get(GamePacketTypes.CLIENTBOUND_MOVE_MINECART_ALONG_TRACK), Protocol777.S2C_MOVE_MINECART_ALONG_TRACK);
		assertEquals(s2c.get(GamePacketTypes.CLIENTBOUND_MOVE_ENTITY_ROT), Protocol777.S2C_MOVE_ENTITY_ROT);
		assertEquals(s2c.get(GamePacketTypes.CLIENTBOUND_OPEN_SCREEN), Protocol777.S2C_OPEN_SCREEN);
		assertEquals(s2c.get(PingPacketTypes.CLIENTBOUND_PONG_RESPONSE), Protocol777.S2C_PONG_RESPONSE);
		assertEquals(s2c.get(GamePacketTypes.CLIENTBOUND_PLAYER_POSITION), Protocol777.S2C_PLAYER_POSITION);
		assertEquals(s2c.get(GamePacketTypes.CLIENTBOUND_PLAYER_ROTATION), Protocol777.S2C_PLAYER_ROTATION);
		assertEquals(s2c.get(GamePacketTypes.CLIENTBOUND_REMOVE_ENTITIES), Protocol777.S2C_REMOVE_ENTITIES);
		assertEquals(s2c.get(GamePacketTypes.CLIENTBOUND_REMOVE_MOB_EFFECT), Protocol777.S2C_REMOVE_MOB_EFFECT);
		assertEquals(s2c.get(GamePacketTypes.CLIENTBOUND_RESPAWN), Protocol777.S2C_RESPAWN);
		assertEquals(s2c.get(GamePacketTypes.CLIENTBOUND_ROTATE_HEAD), Protocol777.S2C_ROTATE_HEAD);
		assertEquals(s2c.get(GamePacketTypes.CLIENTBOUND_SECTION_BLOCKS_UPDATE), Protocol777.S2C_SECTION_BLOCKS_UPDATE);
		assertEquals(s2c.get(GamePacketTypes.CLIENTBOUND_SET_BORDER_LERP_SIZE), Protocol777.S2C_SET_BORDER_LERP_SIZE);
		assertEquals(s2c.get(GamePacketTypes.CLIENTBOUND_SET_BORDER_SIZE), Protocol777.S2C_SET_BORDER_SIZE);
		assertEquals(s2c.get(GamePacketTypes.CLIENTBOUND_SET_CHUNK_CACHE_CENTER), Protocol777.S2C_SET_CHUNK_CACHE_CENTER);
		assertEquals(s2c.get(GamePacketTypes.CLIENTBOUND_SET_CHUNK_CACHE_RADIUS), Protocol777.S2C_SET_CHUNK_CACHE_RADIUS);
		assertEquals(s2c.get(GamePacketTypes.CLIENTBOUND_SET_ENTITY_DATA), Protocol777.S2C_SET_ENTITY_DATA);
		assertEquals(s2c.get(GamePacketTypes.CLIENTBOUND_SET_ENTITY_LINK), Protocol777.S2C_SET_ENTITY_LINK);
		assertEquals(s2c.get(GamePacketTypes.CLIENTBOUND_SET_ENTITY_MOTION), Protocol777.S2C_SET_ENTITY_MOTION);
		assertEquals(s2c.get(GamePacketTypes.CLIENTBOUND_SET_EQUIPMENT), Protocol777.S2C_SET_EQUIPMENT);
		assertEquals(s2c.get(GamePacketTypes.CLIENTBOUND_SET_HEALTH), Protocol777.S2C_SET_HEALTH);
		assertEquals(s2c.get(GamePacketTypes.CLIENTBOUND_SET_HELD_SLOT), Protocol777.S2C_SET_HELD_SLOT);
		assertEquals(s2c.get(GamePacketTypes.CLIENTBOUND_SET_PASSENGERS), Protocol777.S2C_SET_PASSENGERS);
		assertEquals(s2c.get(GamePacketTypes.CLIENTBOUND_SET_PLAYER_INVENTORY), Protocol777.S2C_SET_PLAYER_INVENTORY);
		assertEquals(s2c.get(GamePacketTypes.CLIENTBOUND_SET_SCORE), Protocol777.S2C_SET_SCORE);
		assertEquals(s2c.get(GamePacketTypes.CLIENTBOUND_SET_TIME), Protocol777.S2C_SET_TIME);
		assertEquals(s2c.get(GamePacketTypes.CLIENTBOUND_START_CONFIGURATION), Protocol777.S2C_START_CONFIGURATION);
		assertEquals(s2c.get(GamePacketTypes.CLIENTBOUND_TAB_LIST), Protocol777.S2C_TAB_LIST);
		assertEquals(s2c.get(GamePacketTypes.CLIENTBOUND_TELEPORT_ENTITY), Protocol777.S2C_TELEPORT_ENTITY);
		assertEquals(s2c.get(GamePacketTypes.CLIENTBOUND_TICKING_STATE), Protocol777.S2C_TICKING_STATE);
		assertEquals(s2c.get(GamePacketTypes.CLIENTBOUND_UPDATE_ATTRIBUTES), Protocol777.S2C_UPDATE_ATTRIBUTES);
		assertEquals(s2c.get(GamePacketTypes.CLIENTBOUND_UPDATE_MOB_EFFECT), Protocol777.S2C_UPDATE_MOB_EFFECT);
		assertEquals(s2c.get(CommonPacketTypes.CLIENTBOUND_SHOW_DIALOG), Protocol777.S2C_SHOW_DIALOG);

		Map<PacketType<?>, Integer> c2s = new HashMap<>();
		GameProtocols.SERVERBOUND_TEMPLATE.details().listPackets(c2s::put);
		assertEquals(Protocol777.C2S_PLAY_COUNT, c2s.size(), "C2S PLAY packet count changed in MC 26.3");

		assertEquals(c2s.get(GamePacketTypes.SERVERBOUND_CLIENT_TICK_END), Protocol777.C2S_CLIENT_TICK_END);
		assertEquals(c2s.get(GamePacketTypes.SERVERBOUND_CONTAINER_CLICK), Protocol777.C2S_CONTAINER_CLICK);
		assertEquals(c2s.get(GamePacketTypes.SERVERBOUND_CONTAINER_CLOSE), Protocol777.C2S_CONTAINER_CLOSE);
		assertEquals(c2s.get(GamePacketTypes.SERVERBOUND_MOVE_PLAYER_POS), Protocol777.C2S_MOVE_PLAYER_POS);
		assertEquals(c2s.get(GamePacketTypes.SERVERBOUND_MOVE_PLAYER_POS_ROT), Protocol777.C2S_MOVE_PLAYER_POS_ROT);
		assertEquals(c2s.get(GamePacketTypes.SERVERBOUND_MOVE_PLAYER_ROT), Protocol777.C2S_MOVE_PLAYER_ROT);
		assertEquals(c2s.get(GamePacketTypes.SERVERBOUND_MOVE_PLAYER_STATUS_ONLY), Protocol777.C2S_MOVE_PLAYER_STATUS_ONLY);
		assertEquals(c2s.get(GamePacketTypes.SERVERBOUND_MOVE_VEHICLE), Protocol777.C2S_MOVE_VEHICLE);
		assertEquals(c2s.get(GamePacketTypes.SERVERBOUND_PLAYER_ABILITIES), Protocol777.C2S_PLAYER_ABILITIES);
		assertEquals(c2s.get(GamePacketTypes.SERVERBOUND_PLAYER_COMMAND), Protocol777.C2S_PLAYER_COMMAND);
		assertEquals(c2s.get(GamePacketTypes.SERVERBOUND_PLAYER_INPUT), Protocol777.C2S_PLAYER_INPUT);
		assertEquals(c2s.get(GamePacketTypes.SERVERBOUND_PLAYER_LOADED), Protocol777.C2S_PLAYER_LOADED);
		assertEquals(c2s.get(GamePacketTypes.SERVERBOUND_SET_CARRIED_ITEM), Protocol777.C2S_SET_CARRIED_ITEM);
		assertEquals(c2s.get(CommonPacketTypes.SERVERBOUND_CUSTOM_CLICK_ACTION), Protocol777.C2S_CUSTOM_CLICK_ACTION);
	}

	@Test
	void synthesizedPacketsDecodeWithRealMinecraftCodecs() {
		// 1. ClientboundTeleportEntityPacket
		byte[] tp = WireWriter.s2cTeleportEntity(42, new WireReader.Vec3d(12.5, 64.25, -99.75),
			new WireReader.Vec3d(0.1, -0.2, 0.3), 135.5F, -22.25F, true);
		FriendlyByteBuf tpBuf = bodyAfterId(tp, Protocol777.S2C_TELEPORT_ENTITY);
		ClientboundTeleportEntityPacket decodedTp = ClientboundTeleportEntityPacket.STREAM_CODEC.decode(tpBuf);
		assertEquals(0, tpBuf.readableBytes());
		assertEquals(42, decodedTp.id());
		assertEquals(new Vec3(12.5, 64.25, -99.75), decodedTp.change().position());
		assertEquals(new Vec3(0.1, -0.2, 0.3), decodedTp.change().deltaMovement());
		assertEquals(135.5F, decodedTp.change().yRot());
		assertEquals(-22.25F, decodedTp.change().xRot());
		assertTrue(decodedTp.relatives().isEmpty());
		assertTrue(decodedTp.onGround());

		// 2. ClientboundRotateHeadPacket
		byte[] head = WireWriter.s2cRotateHead(77, (byte) 64);
		FriendlyByteBuf headBuf = bodyAfterId(head, Protocol777.S2C_ROTATE_HEAD);
		ClientboundRotateHeadPacket decodedHead = ClientboundRotateHeadPacket.STREAM_CODEC.decode(headBuf);
		assertEquals(0, headBuf.readableBytes());
		assertEquals(90.0F, decodedHead.getYHeadRot(), 1e-4F);

		// 3. ClientboundPlayerPositionPacket
		byte[] pp = WireWriter.s2cPlayerPosition(0, new WireReader.Vec3d(-100.5, 70.0, 200.25),
			new WireReader.Vec3d(0.0, 0.0, 0.0), -45.0F, 15.0F);
		FriendlyByteBuf ppBuf = bodyAfterId(pp, Protocol777.S2C_PLAYER_POSITION);
		ClientboundPlayerPositionPacket decodedPp = ClientboundPlayerPositionPacket.STREAM_CODEC.decode(ppBuf);
		assertEquals(0, ppBuf.readableBytes());
		assertEquals(0, decodedPp.id());
		assertEquals(new Vec3(-100.5, 70.0, 200.25), decodedPp.change().position());
		assertEquals(-45.0F, decodedPp.change().yRot());
		assertEquals(15.0F, decodedPp.change().xRot());
		assertTrue(decodedPp.relatives().isEmpty());

		// 4. ClientboundCooldownPacket
		byte[] cd = WireWriter.s2cCooldown("minecraft:ender_pearl", 15);
		RegistryFriendlyByteBuf cdBuf = new RegistryFriendlyByteBuf(bodyAfterId(cd, Protocol777.S2C_COOLDOWN), RegistryAccess.EMPTY);
		ClientboundCooldownPacket decodedCd = ClientboundCooldownPacket.STREAM_CODEC.decode(cdBuf);
		assertEquals(0, cdBuf.readableBytes());
		assertEquals(Identifier.parse("minecraft:ender_pearl"), decodedCd.cooldownGroup());
		assertEquals(15, decodedCd.duration());

		// 5. Border size & lerp
		byte[] bs = WireWriter.s2cSetBorderSize(500.0);
		FriendlyByteBuf bsBuf = bodyAfterId(bs, Protocol777.S2C_SET_BORDER_SIZE);
		ClientboundSetBorderSizePacket decodedBs = ClientboundSetBorderSizePacket.STREAM_CODEC.decode(bsBuf);
		assertEquals(500.0, decodedBs.getSize());

		byte[] bl = WireWriter.s2cSetBorderLerpSize(500.0, 100.0, 12345L);
		FriendlyByteBuf blBuf = bodyAfterId(bl, Protocol777.S2C_SET_BORDER_LERP_SIZE);
		ClientboundSetBorderLerpSizePacket decodedBl = ClientboundSetBorderLerpSizePacket.STREAM_CODEC.decode(blBuf);
		assertEquals(500.0, decodedBl.getOldSize());
		assertEquals(100.0, decodedBl.getNewSize());
		assertEquals(12345L, decodedBl.getLerpTime());

		// 6. ClientboundGameEventPacket (LEVEL_CHUNKS_LOAD_START) & ClientboundSetHeldSlotPacket
		byte[] ge = WireWriter.s2cGameEvent(Protocol777.GAME_EVENT_LEVEL_CHUNKS_LOAD_START, 0.0F);
		FriendlyByteBuf geBuf = bodyAfterId(ge, Protocol777.S2C_GAME_EVENT);
		ClientboundGameEventPacket decodedGe = ClientboundGameEventPacket.STREAM_CODEC.decode(geBuf);
		assertEquals(0, geBuf.readableBytes());
		assertEquals(ClientboundGameEventPacket.LEVEL_CHUNKS_LOAD_START, decodedGe.getEvent());

		byte[] hs = WireWriter.s2cSetHeldSlot(6);
		FriendlyByteBuf hsBuf = bodyAfterId(hs, Protocol777.S2C_SET_HELD_SLOT);
		ClientboundSetHeldSlotPacket decodedHs = ClientboundSetHeldSlotPacket.STREAM_CODEC.decode(hsBuf);
		assertEquals(0, hsBuf.readableBytes());
		assertEquals(6, decodedHs.slot());

		// 7. ClientboundSetPassengersPacket
		byte[] pass = WireWriter.s2cSetPassengers(99, new int[]{101, 102});
		FriendlyByteBuf passBuf = bodyAfterId(pass, Protocol777.S2C_SET_PASSENGERS);
		ClientboundSetPassengersPacket decodedPass = ClientboundSetPassengersPacket.STREAM_CODEC.decode(passBuf);
		assertEquals(99, decodedPass.getVehicle());
		assertArrayEquals(new int[]{101, 102}, decodedPass.getPassengers());

		// 7. C2S synthesized packets
		FriendlyByteBuf loadedBuf = bodyAfterId(WireWriter.c2sPlayerLoaded(), Protocol777.C2S_PLAYER_LOADED);
		assertEquals(0, loadedBuf.readableBytes());
		ServerboundPlayerLoadedPacket.STREAM_CODEC.decode(loadedBuf);

		FriendlyByteBuf tickBuf = bodyAfterId(WireWriter.c2sClientTickEnd(), Protocol777.C2S_CLIENT_TICK_END);
		assertEquals(ServerboundClientTickEndPacket.INSTANCE, ServerboundClientTickEndPacket.STREAM_CODEC.decode(tickBuf));

		FriendlyByteBuf slotBuf = bodyAfterId(WireWriter.c2sSetCarriedItem(5), Protocol777.C2S_SET_CARRIED_ITEM);
		assertEquals(5, ServerboundSetCarriedItemPacket.STREAM_CODEC.decode(slotBuf).getSlot());

		FriendlyByteBuf closeBuf = bodyAfterId(WireWriter.c2sContainerClose(0), Protocol777.C2S_CONTAINER_CLOSE);
		assertEquals(0, ServerboundContainerClosePacket.STREAM_CODEC.decode(closeBuf).getContainerId());

		FriendlyByteBuf moveBuf = bodyAfterId(WireWriter.c2sMovePlayerPosRot(1.5, 65.0, -3.25, 90.0F, -10.0F, true, false),
			Protocol777.C2S_MOVE_PLAYER_POS_ROT);
		ServerboundMovePlayerPacket.PosRot decodedMove = ServerboundMovePlayerPacket.PosRot.STREAM_CODEC.decode(moveBuf);
		assertEquals(1.5, decodedMove.getX(0));
		assertEquals(65.0, decodedMove.getY(0));
		assertEquals(-3.25, decodedMove.getZ(0));
		assertEquals(90.0F, decodedMove.getYRot(0));
		assertEquals(-10.0F, decodedMove.getXRot(0));
		assertTrue(decodedMove.isOnGround());
		assertFalse(decodedMove.horizontalCollision());

		FriendlyByteBuf cmdBuf = bodyAfterId(WireWriter.c2sPlayerCommand(42, Protocol777.CMD_START_SPRINTING),
			Protocol777.C2S_PLAYER_COMMAND);
		ServerboundPlayerCommandPacket decodedCmd = ServerboundPlayerCommandPacket.STREAM_CODEC.decode(cmdBuf);
		assertEquals(42, decodedCmd.getId());
		assertEquals(ServerboundPlayerCommandPacket.Action.START_SPRINTING, decodedCmd.getAction());
	}

	@Test
	void wireReadersMatchMinecraftPackedCoordsLpVec3VecDeltaAndRelativeMath() throws Exception {
		// ChunkPos, BlockPos, SectionPos
		ChunkPos cp = new ChunkPos(-17, 42);
		FriendlyByteBuf forgetBuf = new FriendlyByteBuf(Unpooled.buffer());
		ClientboundForgetLevelChunkPacket.STREAM_CODEC.encode(forgetBuf, new ClientboundForgetLevelChunkPacket(cp));
		long packedChunk = new WireReader(ByteBufUtil.getBytes(forgetBuf)).readLong();
		long key = WireReader.chunkPosLongToKey(packedChunk);
		assertEquals(-17, WireReader.chunkX(key));
		assertEquals(42, WireReader.chunkZ(key));

		BlockPos bp = new BlockPos(-260, 128, 675);
		assertEquals(WireReader.chunkKey(-17, 42), WireReader.blockPosToChunkKey(bp.asLong()));

		SectionPos sp = SectionPos.of(-17, 8, 42);
		assertEquals(WireReader.chunkKey(-17, 42), WireReader.sectionPosToChunkKey(sp.asLong()));

		// LpVec3 parity
		for (Vec3 v : List.of(Vec3.ZERO, new Vec3(0.5, -0.75, 0.25), new Vec3(12.3, -45.6, 78.9))) {
			ByteBuf buf = Unpooled.buffer();
			LpVec3.write(buf, v);
			byte[] wire = ByteBufUtil.getBytes(buf);
			Vec3 mcRead = LpVec3.read(Unpooled.wrappedBuffer(wire));
			WireReader.Vec3d ourRead = new WireReader(wire).readLpVec3();
			assertEquals(mcRead.x, ourRead.x(), 1e-12);
			assertEquals(mcRead.y, ourRead.y(), 1e-12);
			assertEquals(mcRead.z, ourRead.z(), 1e-12);
		}

		// VecDeltaCodec parity
		VecDeltaCodec codec = new VecDeltaCodec();
		codec.setBase(new Vec3(100.1234, 64.5678, -200.9012));
		Vec3 mcMoved = codec.decode(512, -256, 1024);
		WireReader.Vec3d ourMoved = WireReader.applyVecDelta(new WireReader.Vec3d(100.1234, 64.5678, -200.9012),
			(short) 512, (short) -256, (short) 1024);
		assertEquals(mcMoved.x, ourMoved.x(), 1e-12);
		assertEquals(mcMoved.y, ourMoved.y(), 1e-12);
		assertEquals(mcMoved.z, ourMoved.z(), 1e-12);

		// PositionMoveRotation.calculateAbsolute parity (including ROTATE_DELTA)
		PositionMoveRotation curMc = new PositionMoveRotation(new Vec3(10, 64, -20), new Vec3(0.5, -0.1, 0.2), 45.0F, 10.0F);
		PositionMoveRotation chgMc = new PositionMoveRotation(new Vec3(2, -1, 3), new Vec3(0.1, 0.0, -0.2), 90.0F, -15.0F);
		Set<Relative> rels = EnumSet.of(Relative.X, Relative.Y_ROT, Relative.DELTA_X, Relative.ROTATE_DELTA);
		PositionMoveRotation expected = PositionMoveRotation.calculateAbsolute(curMc, chgMc, rels);

		WireReader.PosMoveRot curOur = new WireReader.PosMoveRot(new WireReader.Vec3d(10, 64, -20), new WireReader.Vec3d(0.5, -0.1, 0.2), 45.0F, 10.0F);
		WireReader.PosMoveRot chgOur = new WireReader.PosMoveRot(new WireReader.Vec3d(2, -1, 3), new WireReader.Vec3d(0.1, 0.0, -0.2), 90.0F, -15.0F);
		WireReader.PosMoveRot actual = WireReader.PosMoveRot.calculateAbsolute(curOur, chgOur, Relative.pack(rels));

		assertEquals(expected.position().x, actual.pos().x(), 1e-9);
		assertEquals(expected.position().y, actual.pos().y(), 1e-9);
		assertEquals(expected.position().z, actual.pos().z(), 1e-9);
		assertEquals(expected.deltaMovement().x, actual.vel().x(), 1e-6);
		assertEquals(expected.deltaMovement().y, actual.vel().y(), 1e-6);
		assertEquals(expected.deltaMovement().z, actual.vel().z(), 1e-6);
		assertEquals(expected.yRot(), actual.yRot(), 1e-6F);
		assertEquals(expected.xRot(), actual.xRot(), 1e-6F);

		// Verify PositionPath.Stepped + ClientboundEntityPositionSyncPacket decoding via WorldStateTracker
		PositionPath stepped = PositionPath.stepped(List.of(
			new PositionStep(new Vec3(1, 2, 3), 1),
			new PositionStep(new Vec3(4, 5, 6), 2)
		));
		ClientboundEntityPositionSyncPacket syncPkt = new ClientboundEntityPositionSyncPacket(10, stepped, 30.0F, -5.0F, true);
		FriendlyByteBuf syncBuf = new FriendlyByteBuf(Unpooled.buffer());
		ClientboundEntityPositionSyncPacket.STREAM_CODEC.encode(syncBuf, syncPkt);
		byte[] syncWire = ByteBufUtil.getBytes(syncBuf);
		WireReader sr = new WireReader(syncWire);
		assertEquals(10, sr.readVarInt());
		assertEquals(1, sr.readVarInt()); // STEPPED
		assertEquals(2, sr.readVarInt()); // 2 steps
		assertEquals(1.0, sr.readDouble());
		assertEquals(2.0, sr.readDouble());
		assertEquals(3.0, sr.readDouble());
		assertEquals(1, sr.readVarInt());
		assertEquals(4.0, sr.readDouble());
		assertEquals(5.0, sr.readDouble());
		assertEquals(6.0, sr.readDouble());
		assertEquals(2, sr.readVarInt());
		assertEquals(30.0F, sr.readFloat());
		assertEquals(-5.0F, sr.readFloat());
		assertTrue(sr.readBoolean());
		assertEquals(0, sr.remaining());

		// Verify ClientboundMoveEntityPacket.Pos with VecDelta.Stepped
		VecDelta steppedDelta = new VecDelta.Stepped(List.of(
			new VecDelta.Stepped.DeltaStep((short) 4096, (short) 0, (short) 0, 1),
			new VecDelta.Stepped.DeltaStep((short) 0, (short) 2048, (short) -4096, 2)
		));
		FriendlyByteBuf mvBuf = new FriendlyByteBuf(Unpooled.buffer());
		ClientboundMoveEntityPacket.Pos.STREAM_CODEC.encode(mvBuf, new ClientboundMoveEntityPacket.Pos(10, steppedDelta, true));
		WireReader mr = new WireReader(ByteBufUtil.getBytes(mvBuf));
		assertEquals(10, mr.readVarInt());
		int props = mr.readVarInt();
		assertEquals(1, props & 1);
		assertEquals(2, props >>> 1);

		// Verify ClientboundSetEntityMotionPacket
		FriendlyByteBuf motBuf = new FriendlyByteBuf(Unpooled.buffer());
		ClientboundSetEntityMotionPacket.STREAM_CODEC.encode(motBuf, new ClientboundSetEntityMotionPacket(10, new Vec3(0.25, 0.5, -0.25)));
		WireReader motR = new WireReader(ByteBufUtil.getBytes(motBuf));
		assertEquals(10, motR.readVarInt());
		WireReader.Vec3d motV = motR.readLpVec3();
		assertEquals(0.25, motV.x(), 1e-3);
		assertEquals(0.5, motV.y(), 1e-3);
		assertEquals(-0.25, motV.z(), 1e-3);
		assertEquals(0, motR.remaining());
	}

	private static FriendlyByteBuf bodyAfterId(byte[] packet, int expectedId) {
		VarInts.Decoded pid = VarInts.readVarInt(packet, 0);
		assertEquals(expectedId, pid.value());
		return new FriendlyByteBuf(Unpooled.wrappedBuffer(packet, pid.nextOffset(), packet.length - pid.nextOffset()));
	}
}
