package mod.kelvinlby.opencrafter.encoder.client;

import mod.kelvinlby.opencrafter.encoder.EncoderLog;
import mod.kelvinlby.opencrafter.encoder.config.EncodeConfig;
import mod.kelvinlby.opencrafter.encoder.mixin.BlockStatePredictionHandlerAccessor;
import mod.kelvinlby.opencrafter.encoder.mixin.ClientLevelAccessor;
import mod.kelvinlby.opencrafter.encoder.mixin.FirstPersonHandsAndItemsAccessor;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.MultiPlayerGameMode;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ServerboundAttackPacket;
import net.minecraft.network.protocol.game.ServerboundClientCommandPacket;
import net.minecraft.network.protocol.game.ServerboundContainerClickPacket;
import net.minecraft.network.protocol.game.ServerboundContainerClosePacket;
import net.minecraft.network.protocol.game.ServerboundInteractPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.network.protocol.game.ServerboundPunchPacket;
import net.minecraft.network.protocol.game.ServerboundSetCarriedItemPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemOnPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemPacket;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.EntityHitResult;

import java.util.List;

/**
 * Re-enacts the recorded client's actions through the game's own code paths, delegating digging
 * state to {@link DigTracker} and auto-opened inventory lifecycle to {@link AutoInventoryController}.
 */
final class ActionReplayer {
	private final Minecraft minecraft;
	private final ScreenPointer pointer = new ScreenPointer();
	private final DigTracker digs;
	private final AutoInventoryController autoInventory;

	ActionReplayer(Minecraft minecraft) {
		this(minecraft, new EncodeConfig.Preprocess());
	}

	ActionReplayer(Minecraft minecraft, EncodeConfig.Preprocess preprocess) {
		this.minecraft = minecraft;
		this.digs = new DigTracker(minecraft, preprocess.maxActiveDigDistance, preprocess.maxIdleDigTicks);
		this.autoInventory = new AutoInventoryController(minecraft, preprocess.inventoryCloseGraceTicks);
	}

	boolean isDigging() {
		return digs.isDigging();
	}

	long inventoryAutoClosed() {
		return autoInventory.inventoryAutoClosed();
	}

	long abandonedDigsAborted() {
		return digs.abandonedDigsAborted();
	}

	/** Re-enacts one tick's actions, in the order they were sent (screens open or not). */
	void replayTick(LocalPlayer player, List<Packet<?>> actions, boolean snapMainHand, boolean anyActivity,
					boolean nextHasClick0, boolean abortAbandonedDigs, boolean autoCloseInventory) {
		if (abortAbandonedDigs) {
			digs.abortAbandonedIfStale(player, actions);
		}
		digs.continueDigging(player, actions);
		boolean clicked0ThisTick = false;
		for (Packet<?> packet : actions) {
			if (packet instanceof ServerboundContainerClickPacket click && click.containerId() == player.inventoryMenu.containerId) {
				clicked0ThisTick = true;
			}
			try {
				replay(player, packet);
			} catch (RuntimeException e) {
				EncoderLog.warnThrottled("replay-action", "Skipped a recorded action that failed to replay", e);
			}
		}
		if (snapMainHand) {
			snapMainHand(player);
		}
		if (autoCloseInventory) {
			autoInventory.update(player, clicked0ThisTick, anyActivity, nextHasClick0);
		}
	}

	void reset() {
		digs.reset();
		autoInventory.reset();
	}

	private static void snapMainHand(LocalPlayer player) {
		FirstPersonHandsAndItemsAccessor hands = (FirstPersonHandsAndItemsAccessor) player.firstPersonHandsAndItems();
		hands.openCrafterEncoder$setMainHandItem(player.getMainHandItem());
		hands.openCrafterEncoder$setMainHandHeight(1.0F);
		hands.openCrafterEncoder$setOMainHandHeight(1.0F);
	}

	private void replay(LocalPlayer player, Packet<?> packet) {
		MultiPlayerGameMode gameMode = minecraft.gameMode;
		switch (packet) {
			case ServerboundSetCarriedItemPacket carried -> player.getInventory().setSelectedSlot(carried.getSlot());
			case ServerboundPlayerActionPacket action -> replayPlayerAction(player, gameMode, action);
			case ServerboundPunchPacket punch -> {
				player.swing(InteractionHand.MAIN_HAND, player.getMainHandItem().getAttackAnimation(), false);
				player.connection.send(punch);
			}
			case ServerboundUseItemOnPacket use -> replayUseItemOn(player, gameMode, use);
			case ServerboundUseItemPacket use -> replayUseItem(player, gameMode, use);
			case ServerboundAttackPacket attack -> replayAttack(player, gameMode, attack);
			case ServerboundInteractPacket interact -> replayInteract(player, gameMode, interact);
			case ServerboundContainerClickPacket click -> replayContainerClick(player, gameMode, click);
			case ServerboundContainerClosePacket close -> replayContainerClose(player, close);
			case ServerboundClientCommandPacket command when command.getAction() == ServerboundClientCommandPacket.Action.PERFORM_RESPAWN -> player.respawn();
			default -> player.connection.send(packet);
		}
	}

	private void replayPlayerAction(LocalPlayer player, MultiPlayerGameMode gameMode, ServerboundPlayerActionPacket action) {
		switch (action.getAction()) {
			case START_DESTROY_BLOCK -> digs.startDigging(gameMode, action, this::forceNextSequence);
			case STOP_DESTROY_BLOCK -> digs.finishDigging(player, gameMode, action, this::forceNextSequence);
			case ABORT_DESTROY_BLOCK -> digs.abortDigging(player, gameMode, action);
			case CHANGE_DESTROY_DIRECTION -> {
				digs.changeDirection(action.getDirection());
				player.connection.send(action);
			}
			case RELEASE_USE_ITEM -> gameMode.releaseUsingItem(player);
			case DROP_ITEM -> gameMode.dropItem(player, false);
			case DROP_ALL_ITEMS -> gameMode.dropItem(player, true);
			default -> player.connection.send(action);
		}
	}

	private void replayUseItemOn(LocalPlayer player, MultiPlayerGameMode gameMode, ServerboundUseItemOnPacket use) {
		ItemStack held = player.getItemInHand(use.hand());
		int countBefore = held.getCount();
		forceNextSequence(use.sequence());
		InteractionResult result = gameMode.useItemOn(player, use.hand(), use.hitResult());
		if (swingsHere(result)) {
			player.swing(use.hand(), held.getInteractAnimation(), false);
			if (!held.isEmpty() && (held.getCount() != countBefore || player.hasInfiniteMaterials())) {
				player.itemUsed(use.hand());
			}
		}
	}

	private void replayUseItem(LocalPlayer player, MultiPlayerGameMode gameMode, ServerboundUseItemPacket use) {
		ItemStack held = player.getItemInHand(use.hand());
		float yRot = player.getYRot();
		float xRot = player.getXRot();
		player.setYRot(use.yRot());
		player.setXRot(use.xRot());
		forceNextSequence(use.sequence());
		InteractionResult result = gameMode.useItem(player, use.hand());
		player.setYRot(yRot);
		player.setXRot(xRot);
		if (result instanceof InteractionResult.Success) {
			if (swingsHere(result)) {
				player.swing(use.hand(), held.getInteractAnimation(), false);
			}
			player.itemUsed(use.hand());
		}
	}

	private void replayAttack(LocalPlayer player, MultiPlayerGameMode gameMode, ServerboundAttackPacket attack) {
		Entity entity = player.level().getEntity(attack.entityId());
		if (entity == null) {
			player.connection.send(attack);
		} else {
			gameMode.attack(player, entity);
		}
	}

	private void replayInteract(LocalPlayer player, MultiPlayerGameMode gameMode, ServerboundInteractPacket interact) {
		Entity entity = player.level().getEntity(interact.entityId());
		if (entity == null) {
			player.connection.send(interact);
			return;
		}
		EntityHitResult hit = new EntityHitResult(entity, entity.position().add(interact.location()));
		InteractionResult result = gameMode.interact(player, entity, hit, interact.hand());
		if (swingsHere(result)) {
			player.swing(interact.hand(), player.getItemInHand(interact.hand()).getInteractAnimation(), false);
		}
	}

	/** Clicks happen in the open menu; the player's own inventory screen is opened first if the recorded client had it open. */
	private void replayContainerClick(LocalPlayer player, MultiPlayerGameMode gameMode, ServerboundContainerClickPacket click) {
		autoInventory.ensureOpenForClick(player, click);
		if (player.containerMenu.containerId != click.containerId()) {
			player.connection.send(click);
			return;
		}
		autoInventory.onClickAccepted(player, click);
		pointer.pointAt(minecraft, click.slotNum());
		gameMode.handleContainerInput(click.containerId(), click.slotNum(), click.buttonNum(), click.containerInput(), player);
	}

	private void replayContainerClose(LocalPlayer player, ServerboundContainerClosePacket close) {
		if (minecraft.gui.screen() != null && player.containerMenu.containerId == close.getContainerId()) {
			autoInventory.onContainerClosed(player, close.getContainerId());
			player.closeContainer();
		} else {
			player.connection.send(close);
		}
	}

	/** The next prediction gets the recorded sequence number, so the recorded acknowledgements resolve it. */
	private void forceNextSequence(int sequence) {
		ClientLevel level = minecraft.level;
		if (level != null) {
			((BlockStatePredictionHandlerAccessor) ((ClientLevelAccessor) level).openCrafterEncoder$predictionHandler()).openCrafterEncoder$setCurrentSequenceNr(sequence - 1);
		}
	}

	private static boolean swingsHere(InteractionResult result) {
		return result instanceof InteractionResult.Success success && success.swingSource() == InteractionResult.SwingSource.PREDICTED;
	}
}
