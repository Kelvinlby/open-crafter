package mod.kelvinlby.opencrafter.encoder.client;

import mod.kelvinlby.opencrafter.encoder.config.EncodeConfig;
import mod.kelvinlby.opencrafter.encoder.config.Job;
import mod.kelvinlby.opencrafter.encoder.mixin.DeltaTrackerTimerAccessor;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.util.Util;
import org.jspecify.annotations.Nullable;

import java.util.function.BooleanSupplier;
import java.util.function.LongConsumer;

/**
 * Advances the virtual replay clock one frame period at a time, aligns tick phase, manages
 * pre-roll seek render skipping, and waits for chunk mesh settling before capturing selected frames.
 */
final class FramePacer {
	/** Warm up normal rendering this far before capture begins so chunks and shaders settle cleanly. */
	private static final long SEEK_RENDER_LEAD_MICROS = 250_000;
	private static final long SEEK_RENDER_LEAD_FRAMES = 4;

	private final @Nullable Minecraft minecraft;
	private final Job job;
	private final EncodeConfig config;
	private final VirtualClock clock;
	private final BooleanSupplier allSectionsMeshed;
	private final ReplayStats stats;

	private long loadedMicros;
	private long replayMicros;
	private long elapsedNanos;
	private long frameNumber;
	private long skipFrames;
	private long captureFrames;
	private boolean capturingThisLoop;
	private boolean skipRenderThisLoop;
	private boolean frameDue;
	private int settleRenders;

	FramePacer(Minecraft minecraft, Job job, VirtualClock clock, ReplayStats stats) {
		this(minecraft, job, clock, stats, new ChunkSettler());
	}

	private FramePacer(Minecraft minecraft, Job job, VirtualClock clock, ReplayStats stats, ChunkSettler settler) {
		this(minecraft, job, clock, stats, () -> settler.allSectionsMeshed(minecraft));
	}

	FramePacer(@Nullable Minecraft minecraft, Job job, VirtualClock clock, ReplayStats stats, BooleanSupplier allSectionsMeshed) {
		this.minecraft = minecraft;
		this.job = job;
		this.config = job.config();
		this.clock = clock;
		this.allSectionsMeshed = allSectionsMeshed;
		this.stats = stats;
	}

	void start(long loadedMicros) {
		this.loadedMicros = loadedMicros;
		clock.freeze();
		alignTickPhase();
		replayMicros = loadedMicros;
		skipFrames = (long) (config.startSeconds * config.fps);
		captureFrames = config.maxSeconds > 0 ? (long) Math.ceil(config.maxSeconds * config.fps) : Long.MAX_VALUE;
	}

	void resetLoopFlags() {
		capturingThisLoop = false;
		skipRenderThisLoop = false;
	}

	/**
	 * One loop iteration while playing: either the next frame period (time advances, packets
	 * arrive, ticks run) or, while chunk meshes are still building, the same instant again.
	 */
	void stepPlaying(BooleanSupplier takeSectionsTouched, LongConsumer deliverAtMicros) {
		if (frameDue && (allSectionsMeshed.getAsBoolean() || settleRenders >= config.chunkSettleFrames)) {
			capturingThisLoop = selectedFrame();
			frameDue = false;
			settleRenders = 0;
			return;
		}
		if (frameDue) {
			settleRenders++;
			stats.onSettleRender();
			return;
		}
		advanceFrame(deliverAtMicros);
		boolean selected = selectedFrame();
		if (!selected) {
			skipRenderThisLoop = isFarBeforeCapture();
			return;
		}
		boolean meshesPending = takeSectionsTouched.getAsBoolean() || !allSectionsMeshed.getAsBoolean();
		if (config.chunkSettleFrames > 0 && meshesPending) {
			frameDue = true;
		} else {
			capturingThisLoop = true;
		}
	}

	boolean capturingThisLoop() {
		return capturingThisLoop;
	}

	boolean skipRenderThisLoop() {
		return skipRenderThisLoop;
	}

	boolean frameDue() {
		return frameDue;
	}

	long replayMicros() {
		return replayMicros;
	}

	long elapsedNanos() {
		return elapsedNanos;
	}

	long frameNumber() {
		return frameNumber;
	}

	boolean replayFinished(boolean feedExhausted) {
		return feedExhausted || stats.framesCaptured() >= captureFrames
			|| (job.clip() != null && replayMicros >= job.clip().endMicros());
	}

	private boolean isFarBeforeCapture() {
		if (skipFrames > 0 && frameNumber + SEEK_RENDER_LEAD_FRAMES <= skipFrames) {
			return true;
		}
		return job.clip() != null && replayMicros + SEEK_RENDER_LEAD_MICROS < job.clip().startMicros();
	}

	private boolean selectedFrame() {
		return frameNumber > skipFrames && (job.clip() == null || job.clip().contains(replayMicros));
	}

	private void advanceFrame(LongConsumer deliverAtMicros) {
		// Round the absolute timestamp so fractional frame periods never accumulate drift.
		long nextNanos = Math.round(++frameNumber * 1e9 / config.fps);
		clock.advance(nextNanos - elapsedNanos);
		elapsedNanos = nextNanos;
		replayMicros = loadedMicros + Math.round(elapsedNanos / 1000.0);
		deliverAtMicros.accept(replayMicros);
	}

	/** From now on every frame falls at the configured point within its tick (exactly, when fps is a multiple of 20). */
	private void alignTickPhase() {
		if (minecraft != null && minecraft.getDeltaTracker() instanceof DeltaTracker.Timer timer) {
			DeltaTrackerTimerAccessor access = (DeltaTrackerTimerAccessor) timer;
			access.openCrafterEncoder$setLastMs(Util.getMillis());
			access.openCrafterEncoder$setDeltaTickResidual((float) Math.clamp(config.tickPhase, 0.0, 0.999));
		}
	}
}
