package mod.kelvinlby.opencrafter.encoder.preprocess;

import mod.kelvinlby.opencrafter.encoder.config.EncodeConfig;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.protocol.Packet;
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
import static org.junit.jupiter.api.Assertions.assertTrue;

class SlotPrunerTest {
	private static final PreprocessContext CTX = new PreprocessContext(
		new Vec3(10.5, 64.0, 10.5), new Vec3(10.5, 65.62, 10.5), -64, 320, false, false, false, false,
		ActionRaycast.ALWAYS_FALSE, TickLookahead.EMPTY);

	@Test
	void collapsesScaffoldSilentSwapsIntoContinuousBlockHold() {
		SlotDwellPlan.Builder b = new SlotDwellPlan.Builder();
		b.onServerHeldSlot(1);
		b.onClientSlotSwitch(2);
		b.onMainHandAction();
		b.onClientSlotSwitch(1);
		b.onClientSlotSwitch(2);
		b.onMainHandAction();
		b.onClientSlotSwitch(1);
		b.onClientSlotSwitch(1);
		b.onMainHandAction();

		SlotDwellPlan plan = b.build();
		assertTrue(plan.shouldKeep(0, 2));
		assertFalse(plan.shouldKeep(1, 1));
		assertFalse(plan.shouldKeep(2, 2));
		assertFalse(plan.shouldKeep(3, 1));
		assertTrue(plan.shouldKeep(4, 1));
	}

	@Test
	void preservesSlotOnTotemPopEvenWithoutInteraction() {
		SlotDwellPlan.Builder b = new SlotDwellPlan.Builder();
		b.onServerHeldSlot(1);
		b.onClientSlotSwitch(0);
		b.onTotemPop();
		b.onClientSlotSwitch(2);
		b.onClientSlotSwitch(3);
		b.onMainHandAction();

		SlotDwellPlan plan = b.build();
		assertTrue(plan.shouldKeep(0, 0));
		assertFalse(plan.shouldKeep(1, 2));
		assertTrue(plan.shouldKeep(2, 3));
	}

	@Test
	void integratesWithPreprocessorToEliminateScaffoldStrobing() {
		SlotDwellPlan.Builder b = new SlotDwellPlan.Builder();
		b.onServerHeldSlot(1);
		b.onClientSlotSwitch(2);
		b.onMainHandAction();
		b.onClientSlotSwitch(1);
		b.onClientSlotSwitch(2);
		b.onMainHandAction();
		b.onClientSlotSwitch(1);

		ReplayPreprocessor preprocessor = new ReplayPreprocessor(new EncodeConfig.Preprocess(), new PreprocessPlan(b.build()));
		Packet<?> place = new ServerboundUseItemOnPacket(InteractionHand.MAIN_HAND,
			new BlockHitResult(new Vec3(11, 65, 10), Direction.UP, new BlockPos(11, 64, 10), false), 1);

		ReplayPreprocessor.Result r0 = preprocessor.processTick(
			List.of(new ServerboundSetCarriedItemPacket(2), ServerboundPunchPacket.INSTANCE, place, new ServerboundSetCarriedItemPacket(1)), CTX);
		assertEquals(3, r0.packets().size());
		assertTrue(r0.snapMainHand());

		ReplayPreprocessor.Result r1 = preprocessor.processTick(
			List.of(new ServerboundSetCarriedItemPacket(2), place, new ServerboundSetCarriedItemPacket(1)), CTX);
		assertEquals(1, r1.packets().size());
		assertEquals(place, r1.packets().getFirst());
		assertEquals(3L, preprocessor.stats(0, 0, 0).get("idle_slot_switches_dropped"));
		assertEquals(0L, preprocessor.stats(0, 0, 0).get("silent_swaps_expanded"));
	}
}
