package mod.kelvinlby.opencrafter.client.worldblock;

/**
 * The end of a temporary model drawn exactly over a block the chunk mesh shows again: the model
 * stays until a frame drew it over the block's fresh mesh, so no frame shows neither; while optical
 * flow is captured, until a recorded frame saw that, so the flow hands its pixels over to the block.
 */
public final class Settling {
	/** Longest wait for the section's fresh mesh (ticks): a section out of view may not be remeshed until it is seen. */
	private static final double MAX_MESH_WAIT_TICKS = 40;

	private final SectionRemesh remesh;
	private final double startedAt;
	/** Longest stay over the fresh mesh waiting for a recorded frame (ticks). */
	private final double maxRecordWaitTicks;
	private boolean meshSeen;
	private double settledAt = Double.NaN;
	private boolean recorded;

	/** Starts once the mesher was told to draw the real block again. */
	public Settling(SectionRemesh remesh, double now, double maxRecordWaitTicks) {
		this.remesh = remesh;
		this.startedAt = now;
		this.maxRecordWaitTicks = maxRecordWaitTicks;
	}

	/**
	 * For the frame about to be drawn: whether it shows the block's fresh mesh under the model. The
	 * frame that first notices the mesh may have been prepared before it went live, so it is the next one.
	 */
	public boolean settledThisFrame(double now) {
		if (meshSeen) {
			if (Double.isNaN(settledAt)) {
				settledAt = now;
			}
			return true;
		}
		meshSeen = remesh.meshed() || now - startedAt >= MAX_MESH_WAIT_TICKS;
		return false;
	}

	/** A frame recorded for optical flow drew the model {@link #settledThisFrame settled}. */
	public void noteRecorded() {
		recorded = true;
	}

	/** Once per tick: whether the model can go. {@code waitForRecord}: optical flow is captured. */
	public boolean over(double now, boolean waitForRecord) {
		if (now - startedAt >= MAX_MESH_WAIT_TICKS + maxRecordWaitTicks) {
			return true;
		}
		return !Double.isNaN(settledAt) && (!waitForRecord || recorded || now - settledAt >= maxRecordWaitTicks);
	}

	/** Stops waiting for the mesh (the model goes early). */
	public void cancel() {
		remesh.cancel();
	}
}
