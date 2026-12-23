package mod.kelvinlby.opencrafter.encoder.client;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.network.protocol.game.ServerboundPunchPacket;
import net.minecraft.network.protocol.game.ServerboundSetCarriedItemPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemOnPacket;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ReplayFilterTest {
	private static final ReplayFilter.Context CTX = new ReplayFilter.Context(new Vec3(10.5, 65.62, 10.5), -64, 320, false);

	@Test
	void suppressesOneTickFlickAndReturn() {
		ReplayFilter filter = new ReplayFilter(true);
		Packet<?> t0 = new ServerboundMovePlayerPacket.Rot(10.0F, 5.0F, true, false);
		Packet<?> t1 = new ServerboundMovePlayerPacket.PosRot(10.5, 64.0, 10.5, 175.0F, 45.0F, true, false);
		Packet<?> t2 = new ServerboundMovePlayerPacket.Rot(12.0F, 5.0F, true, false);

		filter.filterTick(List.of(t0), List.of(t1), CTX);
		ReplayFilter.Result r1 = filter.filterTick(List.of(t1), List.of(t2), CTX);
		ReplayFilter.Result r2 = filter.filterTick(List.of(t2), List.of(), CTX);

		ServerboundMovePlayerPacket.PosRot fixed = assertInstanceOf(ServerboundMovePlayerPacket.PosRot.class, r1.packets().getFirst());
		assertEquals(11.0F, fixed.getYRot(0), 0.01F);
		assertEquals(5.0F, fixed.getXRot(0), 0.01F);
		assertEquals(10.5, fixed.getX(0), 1e-6);
		assertEquals(1L, filter.stats(0, 0, 0).get("flicks_suppressed"));

		ServerboundMovePlayerPacket.Rot after = assertInstanceOf(ServerboundMovePlayerPacket.Rot.class, r2.packets().getFirst());
		assertEquals(12.0F, after.getYRot(0), 0.01F);
	}

	@Test
	void preservesSustainedRealTurn() {
		ReplayFilter filter = new ReplayFilter(true);
		Packet<?> t0 = new ServerboundMovePlayerPacket.Rot(0.0F, 0.0F, true, false);
		Packet<?> t1 = new ServerboundMovePlayerPacket.Rot(90.0F, 0.0F, true, false);
		Packet<?> t2 = new ServerboundMovePlayerPacket.Rot(95.0F, 0.0F, true, false);

		filter.filterTick(List.of(t0), List.of(t1), CTX);
		ReplayFilter.Result r1 = filter.filterTick(List.of(t1), List.of(t2), CTX);

		ServerboundMovePlayerPacket.Rot kept = assertInstanceOf(ServerboundMovePlayerPacket.Rot.class, r1.packets().getFirst());
		assertEquals(90.0F, kept.getYRot(0), 0.01F);
		assertEquals(0L, filter.stats(0, 0, 0).get("flicks_suppressed"));
		assertTrue(r1.anyActivity());
	}

	@Test
	void rewritesOffhandSwapAirplaceToMainHand() {
		ReplayFilter filter = new ReplayFilter(true);
		Packet<?> swap1 = new ServerboundPlayerActionPacket(ServerboundPlayerActionPacket.Action.SWAP_ITEM_WITH_OFFHAND, BlockPos.ZERO, Direction.DOWN);
		Packet<?> place = new ServerboundUseItemOnPacket(InteractionHand.OFF_HAND,
			new BlockHitResult(new Vec3(12, 65, 10), Direction.UP, new BlockPos(12, 64, 10), false), 42);
		Packet<?> swap2 = new ServerboundPlayerActionPacket(ServerboundPlayerActionPacket.Action.SWAP_ITEM_WITH_OFFHAND, BlockPos.ZERO, Direction.DOWN);

		ReplayFilter.Result r = filter.filterTick(List.of(swap1, place, swap2), List.of(), CTX);

		assertEquals(1, r.packets().size());
		ServerboundUseItemOnPacket rewritten = assertInstanceOf(ServerboundUseItemOnPacket.class, r.packets().getFirst());
		assertEquals(InteractionHand.MAIN_HAND, rewritten.hand());
		assertEquals(42, rewritten.sequence());
		assertEquals(1L, filter.stats(0, 0, 0).get("offhand_airplaces_rewritten"));
	}

	@Test
	void expandsSameTickSilentHotbarSwapAcrossNextTick() {
		ReplayFilter filter = new ReplayFilter(true);
		Packet<?> toObsidian = new ServerboundSetCarriedItemPacket(8);
		Packet<?> place = new ServerboundUseItemOnPacket(InteractionHand.MAIN_HAND,
			new BlockHitResult(new Vec3(11, 65, 10), Direction.UP, new BlockPos(11, 64, 10), false), 7);
		Packet<?> backToSword = new ServerboundSetCarriedItemPacket(0);

		ReplayFilter.Result t0 = filter.filterTick(List.of(toObsidian, ServerboundPunchPacket.INSTANCE, place, backToSword), List.of(), CTX);
		assertTrue(t0.snapMainHand());
		assertEquals(3, t0.packets().size());
		assertEquals(8, assertInstanceOf(ServerboundSetCarriedItemPacket.class, t0.packets().getFirst()).getSlot());
		assertEquals(1L, filter.stats(0, 0, 0).get("silent_swaps_expanded"));

		ReplayFilter.Result t1 = filter.filterTick(List.of(), List.of(), CTX);
		assertTrue(t1.snapMainHand());
		assertEquals(1, t1.packets().size());
		assertEquals(0, assertInstanceOf(ServerboundSetCarriedItemPacket.class, t1.packets().getFirst()).getSlot());
	}

	@Test
	void dropsOutOfWorldAndFarDiggingPackets() {
		ReplayFilter filter = new ReplayFilter(true);
		Packet<?> oow = new ServerboundPlayerActionPacket(ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK, new BlockPos(10, -999, 10), Direction.DOWN);
		Packet<?> high = new ServerboundPlayerActionPacket(ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK, new BlockPos(10, 1484, 10), Direction.UP);
		Packet<?> far = new ServerboundPlayerActionPacket(ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK, new BlockPos(30, 65, 10), Direction.UP);
		Packet<?> valid = new ServerboundPlayerActionPacket(ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK, new BlockPos(12, 65, 10), Direction.UP);

		ReplayFilter.Result r = filter.filterTick(List.of(oow, high, far, valid), List.of(), CTX);
		assertEquals(1, r.packets().size());
		assertEquals(new BlockPos(12, 65, 10), assertInstanceOf(ServerboundPlayerActionPacket.class, r.packets().getFirst()).getPos());
		assertEquals(3L, filter.stats(0, 0, 0).get("out_of_world_digs_dropped"));
	}

	@Test
	void detectsSmallMovementOrRotationAsActivity() {
		ReplayFilter filter = new ReplayFilter(true);
		Packet<?> p0 = new ServerboundMovePlayerPacket.PosRot(10.0, 64.0, 10.0, 0.0F, 0.0F, true, false);
		Packet<?> p1 = new ServerboundMovePlayerPacket.PosRot(10.0, 64.0, 10.0, 0.0F, 0.0F, true, false);
		Packet<?> p2 = new ServerboundMovePlayerPacket.PosRot(10.001, 64.0, 10.0, 0.0F, 0.0F, true, false);
		Packet<?> p3 = new ServerboundMovePlayerPacket.Rot(0.05F, 0.0F, true, false);

		assertFalse(filter.filterTick(List.of(p0), List.of(p1), CTX).anyActivity());
		assertFalse(filter.filterTick(List.of(p1), List.of(p2), CTX).anyActivity());
		assertTrue(filter.filterTick(List.of(p2), List.of(p3), CTX).anyActivity());
		assertTrue(filter.filterTick(List.of(p3), List.of(), CTX).anyActivity());
	}
}
