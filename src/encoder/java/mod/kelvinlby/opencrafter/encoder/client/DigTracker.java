package mod.kelvinlby.opencrafter.encoder.client;

import mod.kelvinlby.opencrafter.encoder.mixin.MultiPlayerGameModeAccessor;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.MultiPlayerGameMode;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.network.protocol.game.ServerboundPunchPacket;
import net.minecraft.world.level.block.state.BlockState;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.function.IntConsumer;

/** Tracks active block-breaking progress and aborts abandoned/out-of-range digs cleanly. */
final class DigTracker {
	private static final float JUST_BELOW_BREAK = 0.999F;

	private final Minecraft minecraft;
	private final double maxActiveDigDistSq;
	private final int maxIdleDigTicks;
	private @Nullable BlockPos digPos;
	private @Nullable Direction digDirection;
	private int idleDigTicks;
	private long abandonedDigsAborted;

	DigTracker(Minecraft minecraft, double maxActiveDigDistance, int maxIdleDigTicks) {
		this.minecraft = minecraft;
		this.maxActiveDigDistSq = maxActiveDigDistance * maxActiveDigDistance;
		this.maxIdleDigTicks = maxIdleDigTicks;
	}

	boolean isDigging() {
		return digPos != null;
	}

	long abandonedDigsAborted() {
		return abandonedDigsAborted;
	}

	void reset() {
		digPos = null;
		digDirection = null;
		idleDigTicks = 0;
	}

	void changeDirection(Direction direction) {
		this.digDirection = direction;
	}

	void abortAbandonedIfStale(LocalPlayer player, List<Packet<?>> actions) {
		if (digPos == null) {
			return;
		}
		boolean active = actions.contains(ServerboundPunchPacket.INSTANCE) || hasDigAction(actions);
		idleDigTicks = active ? 0 : idleDigTicks + 1;
		ClientLevel level = minecraft.level;
		boolean stale = level == null
			|| digPos.getY() < level.getMinY()
			|| digPos.getY() > level.getMaxY()
			|| level.getBlockState(digPos).isAir()
			|| digPos.distToCenterSqr(player.getEyePosition()) > maxActiveDigDistSq
			|| idleDigTicks > maxIdleDigTicks;
		if (stale) {
			MultiPlayerGameMode gameMode = minecraft.gameMode;
			if (gameMode != null && gameMode.isDestroying()) {
				gameMode.stopDestroyBlock();
			}
			digPos = null;
			digDirection = null;
			idleDigTicks = 0;
			abandonedDigsAborted++;
		}
	}

	/**
	 * A held attack on the block being broken (the recorded tick has a punch and no other dig action):
	 * the cracks grow as in vanilla, but the break itself waits for the recorded one.
	 */
	void continueDigging(LocalPlayer player, List<Packet<?>> actions) {
		if (digPos == null || digDirection == null || !actions.contains(ServerboundPunchPacket.INSTANCE) || hasDigAction(actions)) {
			return;
		}
		MultiPlayerGameMode gameMode = minecraft.gameMode;
		MultiPlayerGameModeAccessor state = (MultiPlayerGameModeAccessor) gameMode;
		BlockState block = player.level().getBlockState(digPos);
		float progress = state.openCrafterEncoder$destroyProgress() + block.getDestroyProgress(player, player.level(), digPos);
		if (progress < 1.0F || state.openCrafterEncoder$destroyDelay() > 0) {
			gameMode.continueDestroyBlock(digPos, digDirection);
		} else {
			state.openCrafterEncoder$setDestroyProgress(Math.max(state.openCrafterEncoder$destroyProgress(), JUST_BELOW_BREAK));
			player.level().destroyBlockProgress(player.getId(), digPos, gameMode.getDestroyStage());
		}
	}

	void startDigging(MultiPlayerGameMode gameMode, ServerboundPlayerActionPacket action, IntConsumer forceNextSequence) {
		forceNextSequence.accept(action.getSequence());
		gameMode.startDestroyBlock(action.getPos(), action.getDirection());
		boolean digging = gameMode.isDestroying();
		digPos = digging ? action.getPos() : null;
		digDirection = digging ? action.getDirection() : null;
		idleDigTicks = 0;
	}

	/** The recorded client finished the break: completes it through the game mode, with its sequence. */
	void finishDigging(LocalPlayer player, MultiPlayerGameMode gameMode, ServerboundPlayerActionPacket action,
					   IntConsumer forceNextSequence) {
		BlockPos pos = action.getPos();
		forceNextSequence.accept(action.getSequence());
		if (gameMode.isDestroying() && pos.equals(digPos)) {
			MultiPlayerGameModeAccessor state = (MultiPlayerGameModeAccessor) gameMode;
			state.openCrafterEncoder$setDestroyDelay(0);
			state.openCrafterEncoder$setDestroyProgress(1.0F);
			gameMode.continueDestroyBlock(pos, action.getDirection());
		} else {
			gameMode.destroyBlock(pos);
			player.connection.send(action);
		}
		digPos = null;
		digDirection = null;
	}

	void abortDigging(LocalPlayer player, MultiPlayerGameMode gameMode, ServerboundPlayerActionPacket action) {
		if (gameMode.isDestroying()) {
			gameMode.stopDestroyBlock();
		} else {
			player.connection.send(action);
		}
		digPos = null;
		digDirection = null;
	}

	private static boolean hasDigAction(List<Packet<?>> actions) {
		for (Packet<?> packet : actions) {
			if (packet instanceof ServerboundPlayerActionPacket action && switch (action.getAction()) {
				case START_DESTROY_BLOCK, STOP_DESTROY_BLOCK, ABORT_DESTROY_BLOCK -> true;
				default -> false;
			}) {
				return true;
			}
		}
		return false;
	}
}
