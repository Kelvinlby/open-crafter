package mod.kelvinlby.opencrafter.encoder.preprocess;

import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ServerboundAttackPacket;
import net.minecraft.network.protocol.game.ServerboundInteractPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemOnPacket;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySelector;
import net.minecraft.world.entity.projectile.ProjectileUtil;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/**
 * Strict live-world raycast and reach checker backed by {@link Level} and {@link LocalPlayer}.
 * Checks exact {@link ClipContext.Block#OUTLINE} block shapes, full occlusion, exact block face,
 * directional block facing orientation, entity bounding boxes, and vanilla interaction ranges.
 */
public final class LiveActionRaycast implements ActionRaycast {
	private final LocalPlayer player;
	private final Level level;

	public LiveActionRaycast(LocalPlayer player, Level level) {
		this.player = player;
		this.level = level;
	}

	@Override
	public boolean satisfies(Rotation candidate, Rotation original, Packet<?> action, int selectedSlot) {
		return switch (action) {
			case ServerboundUseItemOnPacket use -> satisfiesUseItemOn(candidate, original, use, selectedSlot);
			case ServerboundPlayerActionPacket dig -> satisfiesDigAction(candidate, dig);
			case ServerboundAttackPacket attack -> hitsEntity(candidate, attack.entityId());
			case ServerboundInteractPacket interact -> hitsEntity(candidate, interact.entityId());
			default -> false;
		};
	}

	private boolean satisfiesUseItemOn(Rotation candidate, Rotation original, ServerboundUseItemOnPacket use, int selectedSlot) {
		BlockPos targetPos = use.hitResult().getBlockPos();
		Direction targetFace = use.hitResult().getDirection();
		if (!hitsBlock(candidate, targetPos, targetFace)) {
			return false;
		}
		ItemStack held = use.hand() == InteractionHand.MAIN_HAND && selectedSlot >= 0 && selectedSlot < 9
			? player.getInventory().getItem(selectedSlot)
			: player.getItemInHand(use.hand());
		if (held.getItem() instanceof BlockItem blockItem) {
			BlockState state = blockItem.getBlock().defaultBlockState();
			if (state.hasProperty(BlockStateProperties.HORIZONTAL_FACING) || state.hasProperty(BlockStateProperties.FACING)) {
				if (Direction.fromYRot(candidate.yaw()) != Direction.fromYRot(original.yaw())) {
					return false;
				}
			}
			if (state.hasProperty(BlockStateProperties.FACING)) {
				if (verticalFacing(candidate.pitch()) != verticalFacing(original.pitch())) {
					return false;
				}
			}
		}
		return true;
	}

	private boolean satisfiesDigAction(Rotation candidate, ServerboundPlayerActionPacket action) {
		return switch (action.getAction()) {
			case START_DESTROY_BLOCK, CHANGE_DESTROY_DIRECTION, STOP_DESTROY_BLOCK ->
				hitsBlock(candidate, action.getPos(), action.getDirection());
			default -> false;
		};
	}

	private boolean hitsBlock(Rotation candidate, BlockPos targetPos, Direction targetFace) {
		double range = player.blockInteractionRange();
		Vec3 eye = player.getEyePosition();
		Vec3 look = candidate.viewVector();
		Vec3 end = eye.add(look.scale(range));
		BlockHitResult hit = level.clip(new ClipContext(eye, end, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, player));
		if (hit.getType() != HitResult.Type.BLOCK) {
			return false;
		}
		return hit.getBlockPos().equals(targetPos)
			&& hit.getDirection() == targetFace
			&& hit.getLocation().distanceToSqr(eye) <= range * range;
	}

	private boolean hitsEntity(Rotation candidate, int entityId) {
		Entity target = level.getEntity(entityId);
		if (target == null || !target.isPickable()) {
			return false;
		}
		double range = player.entityInteractionRange();
		double rangeSq = range * range;
		Vec3 eye = player.getEyePosition();
		Vec3 look = candidate.viewVector();
		Vec3 end = eye.add(look.scale(range));
		BlockHitResult blockHit = level.clip(new ClipContext(eye, end, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, player));
		double maxDistSq = blockHit.getType() == HitResult.Type.MISS
			? rangeSq
			: Math.min(rangeSq, blockHit.getLocation().distanceToSqr(eye));
		AABB searchBox = player.getBoundingBox().expandTowards(look.scale(range)).inflate(1.0);
		EntityHitResult entityHit = ProjectileUtil.getEntityHitResult(
			player, eye, end, searchBox, EntitySelector.CAN_BE_PICKED, maxDistSq);
		return entityHit != null
			&& entityHit.getEntity() == target
			&& entityHit.getLocation().distanceToSqr(eye) <= maxDistSq;
	}

	private static int verticalFacing(float pitch) {
		if (pitch <= -45.0F) {
			return 1;
		}
		if (pitch >= 45.0F) {
			return -1;
		}
		return 0;
	}
}
