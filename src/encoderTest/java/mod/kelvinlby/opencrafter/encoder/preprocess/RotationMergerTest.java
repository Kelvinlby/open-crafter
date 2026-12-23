package mod.kelvinlby.opencrafter.encoder.preprocess;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerInputPacket;
import net.minecraft.network.protocol.game.ServerboundPunchPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemOnPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemPacket;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Input;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RotationMergerTest {
	private static final ActionRaycast ALWAYS_HIT = (candidate, original, action, slot) -> true;

	private static Packet<?> posRot(double x, double y, double z, float yaw, float pitch) {
		return new ServerboundMovePlayerPacket.PosRot(x, y, z, yaw, pitch, true, false);
	}

	private static Packet<?> rot(float yaw, float pitch) {
		return new ServerboundMovePlayerPacket.Rot(yaw, pitch, true, false);
	}

	private static Packet<?> pos(double x, double y, double z) {
		return new ServerboundMovePlayerPacket.Pos(x, y, z, true, false);
	}

	private static Packet<?> useOn(BlockPos pos, Direction face, int seq) {
		return new ServerboundUseItemOnPacket(InteractionHand.MAIN_HAND,
			new BlockHitResult(Vec3.atCenterOf(pos), face, pos, false), seq);
	}

	private static List<List<Packet<?>>> runTicks(RotationMerger merger, List<List<Packet<?>>> ticks, ActionRaycast raycast) {
		List<List<Packet<?>>> results = new ArrayList<>(ticks.size());
		for (int i = 0; i < ticks.size(); i++) {
			List<List<Packet<?>>> future = i + 1 < ticks.size() ? ticks.subList(i + 1, ticks.size()) : List.of();
			PreprocessContext ctx = new PreprocessContext(
				new Vec3(10.5, 65.62, 10.5), -64, 320, false, raycast, TickLookahead.of(future));
			results.add(merger.process(ticks.get(i), ctx));
		}
		return results;
	}

	private static long mergedCount(RotationMerger merger) {
		Map<String, Long> stats = new LinkedHashMap<>();
		merger.collectStats(stats);
		return stats.get("rotations_merged");
	}

	private static Rotation firstRotOf(List<Packet<?>> packets) {
		for (Packet<?> p : packets) {
			if (p instanceof ServerboundMovePlayerPacket move && move.hasRotation()) {
				return new Rotation(move.getYRot(0), move.getXRot(0));
			}
		}
		throw new AssertionError("No rotation packet in " + packets);
	}

	@Test
	void mergesCarrotBonemealFlickAndReturn() {
		RotationMerger merger = new RotationMerger();
		BlockPos farmland = new BlockPos(11, 64, 10);
		BlockPos carrot = new BlockPos(11, 65, 10);

		List<List<Packet<?>>> ticks = List.of(
			List.of(posRot(10.5, 64.0, 10.5, 0.0F, 45.0F), useOn(farmland, Direction.UP, 1)),
			List.of(posRot(10.5, 64.0, 10.5, 0.0F, 38.0F), useOn(carrot, Direction.UP, 2)),
			List.of(posRot(10.5, 64.0, 10.5, 0.0F, 45.0F))
		);

		List<List<Packet<?>>> out = runTicks(merger, ticks, ALWAYS_HIT);
		assertEquals(new Rotation(0.0F, 45.0F), firstRotOf(out.get(1)));
		assertEquals(1L, mergedCount(merger));
	}

	@Test
	void mergesCarrotBonemealDetourBeforeTurningToNextCrop() {
		RotationMerger merger = new RotationMerger();
		BlockPos farmland = new BlockPos(11, 64, 10);
		BlockPos carrot = new BlockPos(11, 65, 10);
		BlockPos nextFarmland = new BlockPos(11, 64, 11);

		// (0,45) -> (0,38) bonemeal -> (25,45) next crop: pitch reverses +7 deg back
		List<List<Packet<?>>> ticks = List.of(
			List.of(posRot(10.5, 64.0, 10.5, 0.0F, 45.0F), useOn(farmland, Direction.UP, 1)),
			List.of(posRot(10.5, 64.0, 10.5, 0.0F, 38.0F), useOn(carrot, Direction.UP, 2)),
			List.of(posRot(10.5, 64.0, 10.5, 25.0F, 45.0F), useOn(nextFarmland, Direction.UP, 3))
		);

		ActionRaycast raycast = (candidate, original, action, slot) ->
			action instanceof ServerboundUseItemOnPacket use && use.hitResult().getBlockPos().equals(carrot);

		List<List<Packet<?>>> out = runTicks(merger, ticks, raycast);
		assertEquals(new Rotation(0.0F, 45.0F), firstRotOf(out.get(1)));
		assertEquals(new Rotation(25.0F, 45.0F), firstRotOf(out.get(2)));
		assertEquals(1L, mergedCount(merger));
	}

	@Test
	void mergesMultiStepBonemealExcursionAsCropGrows() {
		RotationMerger merger = new RotationMerger();
		BlockPos farmland = new BlockPos(11, 64, 10);
		BlockPos carrot = new BlockPos(11, 65, 10);
		BlockPos nextFarmland = new BlockPos(11, 64, 11);

		// (0,45) -> (0,38) bonemeal -> (0,35) bonemeal -> (25,45) next crop
		List<List<Packet<?>>> ticks = List.of(
			List.of(posRot(10.5, 64.0, 10.5, 0.0F, 45.0F), useOn(farmland, Direction.UP, 1)),
			List.of(posRot(10.5, 64.0, 10.5, 0.0F, 38.0F), useOn(carrot, Direction.UP, 2)),
			List.of(posRot(10.5, 64.0, 10.5, 0.0F, 35.0F), useOn(carrot, Direction.UP, 3)),
			List.of(posRot(10.5, 64.0, 10.5, 25.0F, 45.0F), useOn(nextFarmland, Direction.UP, 4))
		);

		ActionRaycast raycast = (candidate, original, action, slot) ->
			action instanceof ServerboundUseItemOnPacket use && use.hitResult().getBlockPos().equals(carrot);

		List<List<Packet<?>>> out = runTicks(merger, ticks, raycast);
		assertEquals(new Rotation(0.0F, 45.0F), firstRotOf(out.get(1)));
		assertEquals(new Rotation(0.0F, 45.0F), firstRotOf(out.get(2)));
		assertEquals(new Rotation(25.0F, 45.0F), firstRotOf(out.get(3)));
		assertEquals(1L, mergedCount(merger));
	}

	@Test
	void mergesSameTickFlickActReturn() {
		RotationMerger merger = new RotationMerger();
		BlockPos carrot = new BlockPos(11, 65, 10);

		List<List<Packet<?>>> ticks = List.of(
			List.of(posRot(10.5, 64.0, 10.5, 0.0F, 45.0F)),
			List.of(rot(0.0F, 38.0F), useOn(carrot, Direction.UP, 2), rot(0.0F, 45.0F))
		);

		List<List<Packet<?>>> out = runTicks(merger, ticks, ALWAYS_HIT);
		ServerboundMovePlayerPacket first = assertInstanceOf(ServerboundMovePlayerPacket.class, out.get(1).get(0));
		assertEquals(45.0F, first.getXRot(0), 0.01F);
		assertEquals(1L, mergedCount(merger));
	}

	@Test
	void preservesSmoothStationaryLookAroundWithoutActions() {
		RotationMerger merger = new RotationMerger();
		List<List<Packet<?>>> ticks = List.of(
			List.of(posRot(10.5, 64.0, 10.5, 0.0F, 0.0F)),
			List.of(posRot(10.5, 64.0, 10.5, 15.0F, 0.0F), ServerboundPunchPacket.INSTANCE),
			List.of(posRot(10.5, 64.0, 10.5, 30.0F, 0.0F)),
			List.of(posRot(10.5, 64.0, 10.5, 0.0F, 0.0F))
		);

		List<List<Packet<?>>> out = runTicks(merger, ticks, ALWAYS_HIT);
		assertEquals(15.0F, firstRotOf(out.get(1)).yaw(), 0.01F);
		assertEquals(30.0F, firstRotOf(out.get(2)).yaw(), 0.01F);
		assertEquals(0L, mergedCount(merger));
	}

	@Test
	void preservesSmoothMonotonicPanEvenWithActions() {
		RotationMerger merger = new RotationMerger();
		BlockPos block = new BlockPos(11, 64, 10);
		List<List<Packet<?>>> ticks = List.of(
			List.of(posRot(10.5, 64.0, 10.5, 0.0F, 45.0F)),
			List.of(posRot(10.5, 64.0, 10.5, 10.0F, 45.0F), useOn(block, Direction.UP, 1)),
			List.of(posRot(10.5, 64.0, 10.5, 20.0F, 45.0F))
		);

		List<List<Packet<?>>> out = runTicks(merger, ticks, ALWAYS_HIT);
		assertEquals(10.0F, firstRotOf(out.get(1)).yaw(), 0.01F);
		assertEquals(0L, mergedCount(merger));
	}

	@Test
	void preservesRightAngleTurnWithoutFalseCancellation() {
		assertFalse(RotationMerger.isReversal(new Rotation(0, 45), new Rotation(10, 45), new Rotation(10, 20)));
		assertTrue(RotationMerger.isReversal(new Rotation(175, 0), new Rotation(-175, 0), new Rotation(175, 0)));
		assertFalse(RotationMerger.isReversal(new Rotation(175, 0), new Rotation(-175, 0), new Rotation(-165, 0)));
	}

	@Test
	void enforcesRotationBeforeMovementPosOrPosRot() {
		RotationMerger merger = new RotationMerger();
		BlockPos carrot = new BlockPos(11, 65, 10);

		// Rotation at tick 1 is immediately followed by movement at tick 2 -> MUST be enforced
		List<List<Packet<?>>> ticks = List.of(
			List.of(posRot(10.5, 64.0, 10.5, 0.0F, 45.0F)),
			List.of(posRot(10.5, 64.0, 10.5, 0.0F, 38.0F), useOn(carrot, Direction.UP, 1)),
			List.of(posRot(10.7, 64.0, 10.5, 0.0F, 45.0F))
		);

		List<List<Packet<?>>> out = runTicks(merger, ticks, ALWAYS_HIT);
		assertEquals(38.0F, firstRotOf(out.get(1)).pitch(), 0.01F);
		assertEquals(0L, mergedCount(merger));
	}

	@Test
	void enforcesRotationWhenDirectionalWasdKeysAreHeld() {
		RotationMerger merger = new RotationMerger();
		BlockPos carrot = new BlockPos(11, 65, 10);
		Input forward = new Input(true, false, false, false, false, false, false);

		List<List<Packet<?>>> ticks = List.of(
			List.of(posRot(10.5, 64.0, 10.5, 0.0F, 45.0F)),
			List.of(new ServerboundPlayerInputPacket(forward), posRot(10.5, 64.0, 10.5, 0.0F, 38.0F), useOn(carrot, Direction.UP, 1)),
			List.of(posRot(10.5, 64.0, 10.5, 0.0F, 45.0F))
		);

		List<List<Packet<?>>> out = runTicks(merger, ticks, ALWAYS_HIT);
		assertEquals(38.0F, firstRotOf(out.get(1)).pitch(), 0.01F);
		assertEquals(0L, mergedCount(merger));
	}

	@Test
	void enforcesRotationOnSneakPoseChange() {
		RotationMerger merger = new RotationMerger();
		BlockPos carrot = new BlockPos(11, 65, 10);
		Input sneak = new Input(false, false, false, false, false, true, false);

		List<List<Packet<?>>> ticks = List.of(
			List.of(posRot(10.5, 64.0, 10.5, 0.0F, 45.0F)),
			List.of(new ServerboundPlayerInputPacket(sneak), posRot(10.5, 64.0, 10.5, 0.0F, 38.0F), useOn(carrot, Direction.UP, 1)),
			List.of(posRot(10.5, 64.0, 10.5, 0.0F, 45.0F))
		);

		List<List<Packet<?>>> out = runTicks(merger, ticks, ALWAYS_HIT);
		assertEquals(38.0F, firstRotOf(out.get(1)).pitch(), 0.01F);
		assertEquals(0L, mergedCount(merger));
	}

	@Test
	void enforcesRotationWhenRaycastFails() {
		RotationMerger merger = new RotationMerger();
		BlockPos carrot = new BlockPos(11, 65, 10);

		List<List<Packet<?>>> ticks = List.of(
			List.of(posRot(10.5, 64.0, 10.5, 0.0F, 45.0F)),
			List.of(posRot(10.5, 64.0, 10.5, 0.0F, 38.0F), useOn(carrot, Direction.UP, 1)),
			List.of(posRot(10.5, 64.0, 10.5, 0.0F, 45.0F))
		);

		List<List<Packet<?>>> out = runTicks(merger, ticks, ActionRaycast.ALWAYS_FALSE);
		assertEquals(38.0F, firstRotOf(out.get(1)).pitch(), 0.01F);
		assertEquals(0L, mergedCount(merger));
	}

	@Test
	void blocksCancellationOnDirectionalUseItemOrDrop() {
		RotationMerger merger = new RotationMerger();
		BlockPos carrot = new BlockPos(11, 65, 10);

		List<List<Packet<?>>> useItemTicks = List.of(
			List.of(posRot(10.5, 64.0, 10.5, 0.0F, 45.0F)),
			List.of(posRot(10.5, 64.0, 10.5, 0.0F, -20.0F),
				useOn(carrot, Direction.UP, 1),
				new ServerboundUseItemPacket(InteractionHand.MAIN_HAND, 2, 0.0F, -20.0F)),
			List.of(posRot(10.5, 64.0, 10.5, 0.0F, 45.0F))
		);
		List<List<Packet<?>>> out1 = runTicks(merger, useItemTicks, ALWAYS_HIT);
		assertEquals(-20.0F, firstRotOf(out1.get(1)).pitch(), 0.01F);
		assertEquals(0L, mergedCount(merger));

		RotationMerger dropMerger = new RotationMerger();
		List<List<Packet<?>>> dropTicks = List.of(
			List.of(posRot(10.5, 64.0, 10.5, 0.0F, 45.0F)),
			List.of(posRot(10.5, 64.0, 10.5, 90.0F, 0.0F),
				useOn(carrot, Direction.UP, 1),
				new ServerboundPlayerActionPacket(ServerboundPlayerActionPacket.Action.DROP_ITEM, BlockPos.ZERO, Direction.DOWN)),
			List.of(posRot(10.5, 64.0, 10.5, 0.0F, 45.0F))
		);
		List<List<Packet<?>>> out2 = runTicks(dropMerger, dropTicks, ALWAYS_HIT);
		assertEquals(90.0F, firstRotOf(out2.get(1)).yaw(), 0.01F);
		assertEquals(0L, mergedCount(dropMerger));
	}

	@Test
	void enforcesRotationBeforeMovementWithPosOnlyPacket() {
		RotationMerger merger = new RotationMerger();
		BlockPos carrot = new BlockPos(11, 65, 10);

		// Tick 1 rotates to 90 deg, tick 2 moves using Pos-only (no rot) -> tick 1's 90 deg governs tick 2!
		List<List<Packet<?>>> ticks = List.of(
			List.of(posRot(10.5, 64.0, 10.5, 0.0F, 0.0F)),
			List.of(rot(90.0F, 0.0F), useOn(carrot, Direction.UP, 1)),
			List.of(pos(10.5, 64.0, 10.7)),
			List.of(posRot(10.5, 64.0, 10.7, 0.0F, 0.0F))
		);

		List<List<Packet<?>>> out = runTicks(merger, ticks, ALWAYS_HIT);
		assertEquals(90.0F, firstRotOf(out.get(1)).yaw(), 0.01F);
		assertEquals(0L, mergedCount(merger));
	}

	@Test
	void mergesAimDelayTickBeforeActionThenReturn() {
		RotationMerger merger = new RotationMerger();
		BlockPos carrot = new BlockPos(11, 65, 10);

		// Tick 1 aims at carrot (0 actions), tick 2 bonemeals carrot at same rot, tick 3 returns to 45 deg
		List<List<Packet<?>>> ticks = List.of(
			List.of(posRot(10.5, 64.0, 10.5, 0.0F, 45.0F)),
			List.of(posRot(10.5, 64.0, 10.5, 0.0F, 38.0F)),
			List.of(posRot(10.5, 64.0, 10.5, 0.0F, 38.0F), useOn(carrot, Direction.UP, 1)),
			List.of(posRot(10.5, 64.0, 10.5, 0.0F, 45.0F))
		);

		List<List<Packet<?>>> out = runTicks(merger, ticks, ALWAYS_HIT);
		assertEquals(45.0F, firstRotOf(out.get(1)).pitch(), 0.01F);
		assertEquals(45.0F, firstRotOf(out.get(2)).pitch(), 0.01F);
		assertEquals(1L, mergedCount(merger));
	}

	@Test
	void preservesClickFollowedBySmoothLookAround() {
		RotationMerger merger = new RotationMerger();
		BlockPos block = new BlockPos(11, 64, 10);

		// Player clicks at 5 deg, then smoothly pans away to 15 -> 25 and nudges back to 20
		List<List<Packet<?>>> ticks = List.of(
			List.of(posRot(10.5, 64.0, 10.5, 0.0F, 45.0F)),
			List.of(posRot(10.5, 64.0, 10.5, 5.0F, 45.0F), useOn(block, Direction.UP, 1)),
			List.of(posRot(10.5, 64.0, 10.5, 15.0F, 45.0F)),
			List.of(posRot(10.5, 64.0, 10.5, 25.0F, 45.0F)),
			List.of(posRot(10.5, 64.0, 10.5, 20.0F, 45.0F))
		);

		List<List<Packet<?>>> out = runTicks(merger, ticks, ALWAYS_HIT);
		assertEquals(5.0F, firstRotOf(out.get(1)).yaw(), 0.01F);
		assertEquals(15.0F, firstRotOf(out.get(2)).yaw(), 0.01F);
		assertEquals(25.0F, firstRotOf(out.get(3)).yaw(), 0.01F);
		assertEquals(0L, mergedCount(merger));
	}

	@Test
	void abortsPendingMultiTickCancelIfLiveRaycastFailsLater() {
		RotationMerger merger = new RotationMerger();
		BlockPos carrot = new BlockPos(11, 65, 10);

		List<List<Packet<?>>> ticks = List.of(
			List.of(posRot(10.5, 64.0, 10.5, 0.0F, 45.0F)),
			List.of(posRot(10.5, 64.0, 10.5, 0.0F, 38.0F), useOn(carrot, Direction.UP, 1)),
			List.of(posRot(10.5, 64.0, 10.5, 0.0F, 35.0F), useOn(carrot, Direction.UP, 2)),
			List.of(posRot(10.5, 64.0, 10.5, 0.0F, 45.0F))
		);

		boolean[] targetStillInView = {true};
		ActionRaycast dynamicRaycast = (candidate, original, action, slot) -> targetStillInView[0];
		List<List<Packet<?>>> out = new ArrayList<>();
		for (int i = 0; i < ticks.size(); i++) {
			if (i == 2) {
				targetStillInView[0] = false; // world/entity moved on tick 2
			}
			List<List<Packet<?>>> future = i + 1 < ticks.size() ? ticks.subList(i + 1, ticks.size()) : List.of();
			PreprocessContext ctx = new PreprocessContext(
				new Vec3(10.5, 65.62, 10.5), -64, 320, false, dynamicRaycast, TickLookahead.of(future));
			out.add(merger.process(ticks.get(i), ctx));
		}

		assertEquals(45.0F, firstRotOf(out.get(1)).pitch(), 0.01F);
		assertEquals(35.0F, firstRotOf(out.get(2)).pitch(), 0.01F); // fail-safe restored real rotation
	}

	@Test
	void mergesRepeatedFlickerCyclesAndResetsOnTeleport() {
		RotationMerger merger = new RotationMerger();
		BlockPos carrot = new BlockPos(11, 65, 10);

		List<List<Packet<?>>> ticks = List.of(
			List.of(posRot(10.5, 64.0, 10.5, 0.0F, 45.0F)),
			List.of(posRot(10.5, 64.0, 10.5, 0.0F, 38.0F), useOn(carrot, Direction.UP, 1)),
			List.of(posRot(10.5, 64.0, 10.5, 0.0F, 45.0F)),
			List.of(posRot(10.5, 64.0, 10.5, 0.0F, 38.0F), useOn(carrot, Direction.UP, 2)),
			List.of(posRot(10.5, 64.0, 10.5, 0.0F, 45.0F))
		);

		List<List<Packet<?>>> out = runTicks(merger, ticks, ALWAYS_HIT);
		assertEquals(45.0F, firstRotOf(out.get(1)).pitch(), 0.01F);
		assertEquals(45.0F, firstRotOf(out.get(3)).pitch(), 0.01F);
		assertEquals(2L, mergedCount(merger));

		// After a server teleport, lastPos is cleared so the first post-teleport tick is never merged.
		merger.onServerTeleport();
		PreprocessContext ctx = new PreprocessContext(
			new Vec3(100.5, 65.62, 100.5), -64, 320, false, ALWAYS_HIT,
			TickLookahead.of(List.of(List.of(posRot(100.5, 64.0, 100.5, 0.0F, 45.0F)))));
		List<Packet<?>> afterTp = merger.process(List.of(posRot(100.5, 64.0, 100.5, 0.0F, 38.0F), useOn(carrot, Direction.UP, 3)), ctx);
		assertEquals(38.0F, firstRotOf(afterTp).pitch(), 0.01F);
	}
}
