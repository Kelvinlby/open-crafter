package mod.kelvinlby.opencrafter.client.vision.flow;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import mod.kelvinlby.opencrafter.client.vision.gpu.SizedTexture;
import mod.kelvinlby.opencrafter.client.vision.gpu.VisionPipelines;
import mod.kelvinlby.opencrafter.client.vision.model.CameraMatrices;
import mod.kelvinlby.opencrafter.client.vision.model.FlowStage;
import org.joml.Vector4f;

/** Owns the intermediate and output GPU textures for {@link FlowRenderer}. */
final class FlowTargets implements AutoCloseable {
	private final SizedTexture work = new SizedTexture("flow work", VisionPipelines.FLOW_WORK_FORMAT);
	private final SizedTexture sceneWork = new SizedTexture("scene flow work", VisionPipelines.FLOW_WORK_FORMAT);
	private final SizedTexture opticalFlowOut = new SizedTexture("optical flow", VisionPipelines.FLOW_FORMAT);
	private final SizedTexture occludedOut = new SizedTexture("flow occluded", VisionPipelines.OCCLUDED_FORMAT);
	private final SizedTexture sceneFlowRows = new SizedTexture("scene flow rows", VisionPipelines.FLOW_WORK_FORMAT);
	private final SizedTexture sceneFlowOut = new SizedTexture("scene flow", VisionPipelines.DEPTH_FORMAT);
	private final SizedTexture depthOut = new SizedTexture("depth", VisionPipelines.DEPTH_FORMAT);

	void ensureOutputs(int width, int height) {
		opticalFlowOut.ensureSize(width, height);
		occludedOut.ensureSize(width, height);
		sceneFlowOut.ensureSize(width * VisionPipelines.SCENE_FLOW_COMPONENTS, height);
		depthOut.ensureSize(width, height);
	}

	void ensureWork(int width, int height) {
		work.ensureSize(width, height);
		sceneWork.ensureSize(width, height);
		sceneFlowRows.ensureSize(width, height);
	}

	void clearFlowOutputs() {
		Vector4f zero = new Vector4f();
		CommandEncoder encoder = RenderSystem.getDevice().createCommandEncoder();
		encoder.clearColorTexture(opticalFlowOut.texture(), zero);
		encoder.clearColorTexture(sceneFlowOut.texture(), zero);
		encoder.clearColorTexture(occludedOut.texture(), zero);
	}

	GpuTextureView workView() {
		return work.view();
	}

	GpuTextureView sceneWorkView() {
		return sceneWork.view();
	}

	GpuTextureView opticalFlowView() {
		return opticalFlowOut.view();
	}

	GpuTextureView occludedView() {
		return occludedOut.view();
	}

	GpuTextureView sceneFlowRowsView() {
		return sceneFlowRows.view();
	}

	GpuTextureView sceneFlowOutView() {
		return sceneFlowOut.view();
	}

	GpuTextureView depthOutView() {
		return depthOut.view();
	}

	FlowStage.Output output(long fromFrameIndex, CameraMatrices matrices) {
		return new FlowStage.Output(opticalFlowOut.texture(), sceneFlowOut.texture(), occludedOut.texture(), depthOut.texture(), fromFrameIndex, matrices);
	}

	@Override
	public void close() {
		work.close();
		sceneWork.close();
		opticalFlowOut.close();
		occludedOut.close();
		sceneFlowRows.close();
		sceneFlowOut.close();
		depthOut.close();
	}
}
