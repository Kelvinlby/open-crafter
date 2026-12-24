package mod.kelvinlby.opencrafter.encoder.client;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.inventory.InventoryScreen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.protocol.game.ServerboundContainerClickPacket;
import net.minecraft.world.inventory.ContainerInput;

/**
 * Tracks auto-opened player inventory screens and closes them once gameplay activity resumes
 * (respecting an in-progress drag/carry grace window).
 */
final class AutoInventoryController {
	private final Minecraft minecraft;
	private final int maxGraceTicks;
	private boolean autoOpenedInventory;
	private boolean inventoryDragging;
	private boolean pendingInventoryClose;
	private int inventoryGraceTicks;
	private long inventoryAutoClosed;

	AutoInventoryController(Minecraft minecraft, int maxGraceTicks) {
		this.minecraft = minecraft;
		this.maxGraceTicks = maxGraceTicks;
	}

	long inventoryAutoClosed() {
		return inventoryAutoClosed;
	}

	void reset() {
		autoOpenedInventory = false;
		inventoryDragging = false;
		pendingInventoryClose = false;
		inventoryGraceTicks = 0;
	}

	void ensureOpenForClick(LocalPlayer player, ServerboundContainerClickPacket click) {
		if (click.containerId() == player.inventoryMenu.containerId && minecraft.gui.screen() == null) {
			minecraft.gui.setScreen(new InventoryScreen(player));
			autoOpenedInventory = true;
			inventoryDragging = false;
			pendingInventoryClose = false;
			inventoryGraceTicks = 0;
		}
	}

	void onClickAccepted(LocalPlayer player, ServerboundContainerClickPacket click) {
		if (click.containerId() == player.inventoryMenu.containerId && click.containerInput() == ContainerInput.QUICK_CRAFT) {
			int stage = click.buttonNum() & 3;
			inventoryDragging = stage != 2;
		}
	}

	void onContainerClosed(LocalPlayer player, int containerId) {
		if (containerId == player.inventoryMenu.containerId) {
			reset();
		}
	}

	void update(LocalPlayer player, boolean clicked0ThisTick, boolean anyActivity, boolean nextHasClick0) {
		if (!(minecraft.gui.screen() instanceof InventoryScreen)) {
			reset();
			return;
		}
		if (!autoOpenedInventory) {
			return;
		}
		boolean carrying = !player.containerMenu.getCarried().isEmpty();
		boolean inProgress = carrying || inventoryDragging || (clicked0ThisTick && nextHasClick0);
		if (anyActivity) {
			pendingInventoryClose = true;
		}
		if (!pendingInventoryClose) {
			inventoryGraceTicks = 0;
			return;
		}
		if (inProgress) {
			if (++inventoryGraceTicks > maxGraceTicks) {
				closeAutoInventory(player);
			}
			return;
		}
		// Close immediately once no click is finishing on this tick; if a click just completed the
		// action on this tick, let this frame show the finished state and close on the next tick.
		if (!clicked0ThisTick) {
			closeAutoInventory(player);
		}
	}

	private void closeAutoInventory(LocalPlayer player) {
		player.closeContainer();
		reset();
		inventoryAutoClosed++;
	}
}
