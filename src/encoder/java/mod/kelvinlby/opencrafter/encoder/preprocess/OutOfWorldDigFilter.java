package mod.kelvinlby.opencrafter.encoder.preprocess;

import net.minecraft.core.BlockPos;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Drops out-of-world or impossible-reach dummy digging packets (e.g. {@code y = -999}). */
public final class OutOfWorldDigFilter implements PreprocessPass {
	public static final double DEFAULT_MAX_DIG_REACH_BLOCKS = 10.0;

	private final double maxDigReachSq;
	private long dropped;

	public OutOfWorldDigFilter() {
		this(DEFAULT_MAX_DIG_REACH_BLOCKS);
	}

	public OutOfWorldDigFilter(double maxDigReachBlocks) {
		this.maxDigReachSq = maxDigReachBlocks * maxDigReachBlocks;
	}

	@Override
	public List<Packet<?>> process(List<Packet<?>> packets, PreprocessContext ctx) {
		List<Packet<?>> out = null;
		for (int i = 0; i < packets.size(); i++) {
			Packet<?> packet = packets.get(i);
			if (isDroppedDig(packet, ctx)) {
				if (out == null) {
					out = new ArrayList<>(packets.subList(0, i));
				}
				dropped++;
			} else if (out != null) {
				out.add(packet);
			}
		}
		return out == null ? packets : out;
	}

	@Override
	public void collectStats(Map<String, Long> out) {
		out.put("out_of_world_digs_dropped", dropped);
	}

	private boolean isDroppedDig(Packet<?> packet, PreprocessContext ctx) {
		if (!(packet instanceof ServerboundPlayerActionPacket action)) {
			return false;
		}
		return switch (action.getAction()) {
			case START_DESTROY_BLOCK, CHANGE_DESTROY_DIRECTION, STOP_DESTROY_BLOCK -> isOutOfWorldOrFar(action.getPos(), ctx);
			case ABORT_DESTROY_BLOCK -> !ctx.digging() && isOutOfWorldOrFar(action.getPos(), ctx);
			default -> false;
		};
	}

	private boolean isOutOfWorldOrFar(BlockPos pos, PreprocessContext ctx) {
		int y = pos.getY();
		return y < ctx.minY() || y >= ctx.maxY() || pos.distToCenterSqr(ctx.eyePos()) > maxDigReachSq;
	}
}
