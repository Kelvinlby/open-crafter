package mod.kelvinlby.opencrafter.client.worldblock;

import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.util.Util;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Waits for a block's chunk section to be drawn from a mesh compiled after a given moment, which
 * shows the block as the mesher was told to draw it from then on. Vanilla reports every section
 * mesh that goes live with its compile's start time (for its own transient blocks), and Sodium
 * reports its meshes the same way, so this holds on every backend and mesher. Any thread.
 */
public final class SectionRemesh {
	private static final Set<SectionRemesh> WAITING = ConcurrentHashMap.newKeySet();

	private final long section;
	private final long sinceNs;
	private volatile boolean meshed;

	private SectionRemesh(long section, long sinceNs) {
		this.section = section;
		this.sinceNs = sinceNs;
	}

	/**
	 * Starts waiting for {@code pos}'s section to be remeshed. Call right after the mesher was told to
	 * draw it differently: every compile that starts from now on sees the change.
	 */
	public static SectionRemesh from(BlockPos pos) {
		SectionRemesh wait = new SectionRemesh(SectionPos.blockToSection(pos.asLong()), Util.getNanos());
		WAITING.add(wait);
		return wait;
	}

	/** Nothing to wait for: the mesh already shows the block as it should. */
	public static SectionRemesh none() {
		SectionRemesh done = new SectionRemesh(0, 0);
		done.meshed = true;
		return done;
	}

	/** A section's mesh went live, compiled by a task that started at {@code compileStartNs} ({@code Util.getNanos}). */
	public static void onMeshLive(long sectionNode, long compileStartNs) {
		if (!WAITING.isEmpty()) {
			WAITING.removeIf(wait -> wait.meshedBy(sectionNode, compileStartNs));
		}
	}

	/** The section is drawn from a mesh that shows the change. */
	public boolean meshed() {
		return meshed;
	}

	/** Stops waiting (the change was given up on). */
	public void cancel() {
		WAITING.remove(this);
	}

	private boolean meshedBy(long sectionNode, long compileStartNs) {
		if (sectionNode == section && compileStartNs >= sinceNs) {
			meshed = true;
		}
		return meshed;
	}
}
