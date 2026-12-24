package mod.kelvinlby.opencrafter.client.vision.capture;

import com.mojang.renderpearl.api.textures.GpuTexture;

/** The flow and depth part of a capture, driven by {@link VisionCapture} on the render thread. */
public interface FlowStage {
	/**
	 * GPU textures holding the published flow and depth streams (top row first), valid until the
	 * next frame. The scene flow texture is three times as wide: one R32F texel per component.
	 *
	 * @param fromFrameIndex index of the frame the flow refers to, or -1 when there was no usable
	 *                       reference (first frame, resize, flow not computed): the flow is then all zero
	 * @param camera         the matrices the captured frame was rendered with
	 */
	record Output(GpuTexture opticalFlow, GpuTexture sceneFlow, GpuTexture occluded, GpuTexture depth, long fromFrameIndex,
		CameraMatrices camera) {
	}

	/**
	 * Called at the start of every rendered frame; {@code capturing} arms the mid-frame snapshots,
	 * {@code trackMotion} also records moving geometry and GUI elements for flow.
	 */
	void onFrameStart(boolean capturing, boolean trackMotion);

	/**
	 * Computes the depth of the frame being captured and, with {@code computeFlow}, the flow from the
	 * reference frame to it; the frame becomes the new reference.
	 */
	Output render(long frameIndex, int width, int height, boolean computeFlow);

	/** The armed frame was not captured after all: discard its snapshots, keep the old reference. */
	void onFrameDropped();

	/** Clears the stored reference frame so the next capture starts fresh with zero flow. */
	default void resetReference() {
	}
}
