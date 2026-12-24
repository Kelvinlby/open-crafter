package mod.kelvinlby.opencrafter.encoder.preprocess;

import mod.kelvinlby.opencrafter.encoder.config.EncodeConfig;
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

class ReplayPreprocessorTest {
	private static PreprocessContext ctx(List<List<Packet<?>>> lookahead, ActionRaycast raycast) {
		return new PreprocessContext(new Vec3(10.5, 64.0, 10.5), new Vec3(10.5, 65.62, 10.5), -64, 320,
			false, false, false, false, raycast, TickLookahead.of(lookahead));
	}

	private static PreprocessContext ctx() {
		return ctx(List.of(), ActionRaycast.ALWAYS_FALSE);
	}

	@Test
	void rewritesOffhandSwapAirplaceToMainHand() {
		ReplayPreprocessor preprocessor = new ReplayPreprocessor(new EncodeConfig.Preprocess(), PreprocessPlan.PASSTHROUGH);
		Packet<?> swap1 = new ServerboundPlayerActionPacket(ServerboundPlayerActionPacket.Action.SWAP_ITEM_WITH_OFFHAND, BlockPos.ZERO, Direction.DOWN);
		Packet<?> place = new ServerboundUseItemOnPacket(InteractionHand.OFF_HAND,
			new BlockHitResult(new Vec3(12, 65, 10), Direction.UP, new BlockPos(12, 64, 10), false), 42);
		Packet<?> swap2 = new ServerboundPlayerActionPacket(ServerboundPlayerActionPacket.Action.SWAP_ITEM_WITH_OFFHAND, BlockPos.ZERO, Direction.DOWN);

		ReplayPreprocessor.Result r = preprocessor.processTick(List.of(swap1, place, swap2), ctx());

		assertEquals(1, r.packets().size());
		ServerboundUseItemOnPacket rewritten = assertInstanceOf(ServerboundUseItemOnPacket.class, r.packets().getFirst());
		assertEquals(InteractionHand.MAIN_HAND, rewritten.hand());
		assertEquals(42, rewritten.sequence());
		assertEquals(1L, preprocessor.stats(0, 0, 0).get("offhand_airplaces_rewritten"));
	}

	@Test
	void expandsSameTickSilentHotbarSwapAcrossNextTick() {
		ReplayPreprocessor preprocessor = new ReplayPreprocessor(new EncodeConfig.Preprocess(), PreprocessPlan.PASSTHROUGH);
		Packet<?> toObsidian = new ServerboundSetCarriedItemPacket(8);
		Packet<?> place = new ServerboundUseItemOnPacket(InteractionHand.MAIN_HAND,
			new BlockHitResult(new Vec3(11, 65, 10), Direction.UP, new BlockPos(11, 64, 10), false), 7);
		Packet<?> backToSword = new ServerboundSetCarriedItemPacket(0);

		ReplayPreprocessor.Result t0 = preprocessor.processTick(List.of(toObsidian, ServerboundPunchPacket.INSTANCE, place, backToSword), ctx());
		assertTrue(t0.snapMainHand());
		assertEquals(3, t0.packets().size());
		assertEquals(8, assertInstanceOf(ServerboundSetCarriedItemPacket.class, t0.packets().getFirst()).getSlot());
		assertEquals(1L, preprocessor.stats(0, 0, 0).get("silent_swaps_expanded"));

		ReplayPreprocessor.Result t1 = preprocessor.processTick(List.of(), ctx());
		assertTrue(t1.snapMainHand());
		assertEquals(1, t1.packets().size());
		assertEquals(0, assertInstanceOf(ServerboundSetCarriedItemPacket.class, t1.packets().getFirst()).getSlot());
	}

	@Test
	void dropsOutOfWorldAndFarDiggingPackets() {
		ReplayPreprocessor preprocessor = new ReplayPreprocessor(new EncodeConfig.Preprocess(), PreprocessPlan.PASSTHROUGH);
		Packet<?> oow = new ServerboundPlayerActionPacket(ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK, new BlockPos(10, -999, 10), Direction.DOWN);
		Packet<?> high = new ServerboundPlayerActionPacket(ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK, new BlockPos(10, 1484, 10), Direction.UP);
		Packet<?> far = new ServerboundPlayerActionPacket(ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK, new BlockPos(30, 65, 10), Direction.UP);
		Packet<?> valid = new ServerboundPlayerActionPacket(ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK, new BlockPos(12, 65, 10), Direction.UP);

		ReplayPreprocessor.Result r = preprocessor.processTick(List.of(oow, high, far, valid), ctx());
		assertEquals(1, r.packets().size());
		assertEquals(new BlockPos(12, 65, 10), assertInstanceOf(ServerboundPlayerActionPacket.class, r.packets().getFirst()).getPos());
		assertEquals(3L, preprocessor.stats(0, 0, 0).get("out_of_world_digs_dropped"));
	}

	@Test
	void detectsSmallMovementOrRotationAsActivity() {
		ReplayPreprocessor preprocessor = new ReplayPreprocessor(new EncodeConfig.Preprocess(), PreprocessPlan.PASSTHROUGH);
		Packet<?> p0 = new ServerboundMovePlayerPacket.PosRot(10.0, 64.0, 10.0, 0.0F, 0.0F, true, false);
		Packet<?> p1 = new ServerboundMovePlayerPacket.PosRot(10.0, 64.0, 10.0, 0.0F, 0.0F, true, false);
		Packet<?> p2 = new ServerboundMovePlayerPacket.PosRot(10.001, 64.0, 10.0, 0.0F, 0.0F, true, false);
		Packet<?> p3 = new ServerboundMovePlayerPacket.Rot(0.05F, 0.0F, true, false);

		assertFalse(preprocessor.processTick(List.of(p0), ctx(List.of(List.of(p1)), ActionRaycast.ALWAYS_FALSE)).anyActivity());
		assertFalse(preprocessor.processTick(List.of(p1), ctx(List.of(List.of(p2)), ActionRaycast.ALWAYS_FALSE)).anyActivity());
		assertTrue(preprocessor.processTick(List.of(p2), ctx(List.of(List.of(p3)), ActionRaycast.ALWAYS_FALSE)).anyActivity());
		assertTrue(preprocessor.processTick(List.of(p3), ctx()).anyActivity());
	}

	@Test
	void respectsIndividualOptionTogglesAndMasterSwitch() {
		EncodeConfig.Preprocess cfg = new EncodeConfig.Preprocess();
		cfg.outOfWorldDigs = false;
		cfg.rotationMerging = false;
		ReplayPreprocessor preprocessor = new ReplayPreprocessor(cfg, PreprocessPlan.PASSTHROUGH);

		Packet<?> oow = new ServerboundPlayerActionPacket(ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK, new BlockPos(10, -999, 10), Direction.DOWN);
		ReplayPreprocessor.Result r = preprocessor.processTick(List.of(oow), ctx());
		assertEquals(1, r.packets().size());
		assertFalse(preprocessor.stats(0, 0, 0).containsKey("out_of_world_digs_dropped"));
		assertFalse(preprocessor.stats(0, 0, 0).containsKey("rotations_merged"));

		EncodeConfig.Preprocess disabled = new EncodeConfig.Preprocess();
		disabled.enabled = false;
		ReplayPreprocessor off = new ReplayPreprocessor(disabled, PreprocessPlan.PASSTHROUGH);
		Packet<?> swap1 = new ServerboundPlayerActionPacket(ServerboundPlayerActionPacket.Action.SWAP_ITEM_WITH_OFFHAND, BlockPos.ZERO, Direction.DOWN);
		Packet<?> place = new ServerboundUseItemOnPacket(InteractionHand.OFF_HAND,
			new BlockHitResult(new Vec3(12, 65, 10), Direction.UP, new BlockPos(12, 64, 10), false), 42);
		Packet<?> swap2 = new ServerboundPlayerActionPacket(ServerboundPlayerActionPacket.Action.SWAP_ITEM_WITH_OFFHAND, BlockPos.ZERO, Direction.DOWN);
		ReplayPreprocessor.Result raw = off.processTick(List.of(swap1, place, swap2), ctx());
		assertEquals(3, raw.packets().size());
	}

	@Test
	void offhandAirplaceSurvivesEmptyTickBeforeClosingSwap() {
		ReplayPreprocessor preprocessor = new ReplayPreprocessor(new EncodeConfig.Preprocess(), PreprocessPlan.PASSTHROUGH);
		Packet<?> swap = new ServerboundPlayerActionPacket(ServerboundPlayerActionPacket.Action.SWAP_ITEM_WITH_OFFHAND, BlockPos.ZERO, Direction.DOWN);
		Packet<?> place = new ServerboundUseItemOnPacket(InteractionHand.OFF_HAND,
			new BlockHitResult(new Vec3(12, 65, 10), Direction.UP, new BlockPos(12, 64, 10), false), 42);

		// Tick 0 opens swap + places offhand; tick 1 is empty (due.isEmpty()); tick 2 has closing swap
		ReplayPreprocessor.Result r0 = preprocessor.processTick(
			List.of(swap, place), ctx(List.of(List.of(), List.of(swap)), ActionRaycast.ALWAYS_FALSE));
		assertEquals(1, r0.packets().size());
		assertEquals(InteractionHand.MAIN_HAND, assertInstanceOf(ServerboundUseItemOnPacket.class, r0.packets().getFirst()).hand());

		ReplayPreprocessor.Result r1 = preprocessor.processTick(List.of(), ctx(List.of(List.of(swap)), ActionRaycast.ALWAYS_FALSE));
		assertTrue(r1.packets().isEmpty());

		ReplayPreprocessor.Result r2 = preprocessor.processTick(List.of(swap), ctx());
		assertTrue(r2.packets().isEmpty());
		assertEquals(1L, preprocessor.stats(0, 0, 0).get("offhand_airplaces_rewritten"));
	}

	@Test
	void wiresNumericPreprocessReachAndLookaheadSettings() {
		EncodeConfig.Preprocess tight = new EncodeConfig.Preprocess();
		tight.maxDigReachBlocks = 4.0;
		tight.rotationLookaheadTicks = 5;
		ReplayPreprocessor preprocessor = new ReplayPreprocessor(tight, PreprocessPlan.PASSTHROUGH);
		assertEquals(5, preprocessor.lookaheadTicks());

		// Eye is at (10.5, 65.62, 10.5). Block (16, 65, 10) is ~6 blocks away: dropped under 4.0 reach, kept under default 10.0.
		Packet<?> midRange = new ServerboundPlayerActionPacket(ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK,
			new BlockPos(16, 65, 10), Direction.UP);
		assertEquals(0, preprocessor.processTick(List.of(midRange), ctx()).packets().size());

		ReplayPreprocessor defaultPrep = new ReplayPreprocessor(new EncodeConfig.Preprocess(), PreprocessPlan.PASSTHROUGH);
		assertEquals(20, defaultPrep.lookaheadTicks());
		assertEquals(1, defaultPrep.processTick(List.of(midRange), ctx()).packets().size());
	}
}
