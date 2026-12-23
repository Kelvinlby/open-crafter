package mod.kelvinlby.opencrafter.encoder.client;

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

class SlotSelectionPlanTest {
	private static final ReplayFilter.Context CTX = new ReplayFilter.Context(new Vec3(10.5, 65.62, 10.5), -64, 320, false);

	@Test
	void collapsesScaffoldSilentSwapsIntoContinuousBlockHold() {
		SlotSelectionPlan.Builder b = new SlotSelectionPlan.Builder();
		b.onServerHeldSlot(1); // starts on pickaxe (slot 1)
		// Tick 1: switch to stone (2), place, switch back to pickaxe (1) [idle]
		b.onClientSlotSwitch(2);
		b.onMainHandAction();
		b.onClientSlotSwitch(1);
		// Tick 2: switch to stone (2), place, switch back to pickaxe (1) [idle]
		b.onClientSlotSwitch(2);
		b.onMainHandAction();
		b.onClientSlotSwitch(1);
		// Tick 3: switch to pickaxe (1), mine [active!]
		b.onClientSlotSwitch(1);
		b.onMainHandAction();

		SlotSelectionPlan plan = b.build();
		assertTrue(plan.shouldKeep(0, 2));   // initial switch 1 -> 2 kept
		assertFalse(plan.shouldKeep(1, 1));  // idle return to pickaxe dropped
		assertFalse(plan.shouldKeep(2, 2));  // redundant switch 2 -> 2 dropped
		assertFalse(plan.shouldKeep(3, 1));  // idle return to pickaxe dropped
		assertTrue(plan.shouldKeep(4, 1));   // real mining switch 2 -> 1 kept
	}

	@Test
	void preservesSlotOnTotemPopEvenWithoutInteraction() {
		SlotSelectionPlan.Builder b = new SlotSelectionPlan.Builder();
		b.onServerHeldSlot(1);
		b.onClientSlotSwitch(0); // totem slot
		b.onTotemPop();
		b.onClientSlotSwitch(2); // stone slot (idle)
		b.onClientSlotSwitch(3); // sword slot
		b.onMainHandAction();

		SlotSelectionPlan plan = b.build();
		assertTrue(plan.shouldKeep(0, 0));   // kept because totem popped
		assertFalse(plan.shouldKeep(1, 2));  // idle stone dropped
		assertTrue(plan.shouldKeep(2, 3));   // kept because sword acted
	}

	@Test
	void integratesWithReplayFilterToEliminateScaffoldStrobing() {
		SlotSelectionPlan.Builder b = new SlotSelectionPlan.Builder();
		b.onServerHeldSlot(1);
		b.onClientSlotSwitch(2);
		b.onMainHandAction();
		b.onClientSlotSwitch(1);
		b.onClientSlotSwitch(2);
		b.onMainHandAction();
		b.onClientSlotSwitch(1);
		SlotSelectionPlan plan = b.build();

		ReplayFilter filter = new ReplayFilter(true, plan);
		Packet<?> place = new ServerboundUseItemOnPacket(InteractionHand.MAIN_HAND,
			new BlockHitResult(new Vec3(11, 65, 10), Direction.UP, new BlockPos(11, 64, 10), false), 1);

		// Tick 0: switch to 2, place, switch back to 1 (idle) -> keeps switch to 2 + place, drops switch to 1
		ReplayFilter.Result r0 = filter.filterTick(
			List.of(new ServerboundSetCarriedItemPacket(2), ServerboundPunchPacket.INSTANCE, place, new ServerboundSetCarriedItemPacket(1)),
			List.of(), CTX);
		assertEquals(3, r0.packets().size());
		assertTrue(r0.snapMainHand());

		// Tick 1: switch to 2 (redundant), place, switch back to 1 (idle) -> drops both switches, stays on 2!
		ReplayFilter.Result r1 = filter.filterTick(
			List.of(new ServerboundSetCarriedItemPacket(2), place, new ServerboundSetCarriedItemPacket(1)),
			List.of(), CTX);
		assertEquals(1, r1.packets().size());
		assertEquals(place, r1.packets().getFirst());
		assertEquals(3L, filter.stats(0, 0, 0).get("idle_slot_switches_dropped"));
		assertEquals(0L, filter.stats(0, 0, 0).get("silent_swaps_expanded"));
	}
}
