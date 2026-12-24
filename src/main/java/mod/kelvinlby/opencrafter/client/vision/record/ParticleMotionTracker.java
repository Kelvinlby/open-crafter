package mod.kelvinlby.opencrafter.client.vision.record;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * Tracks emitted particle quads per render-state layer so each four-vertex quad is recorded
 * under the particle instance that emitted it. Render thread only.
 */
final class ParticleMotionTracker {
	private final Map<Object, Map<Object, List<SubmitKey>>> particleQuads = new IdentityHashMap<>();
	private @Nullable Object currentParticle;

	void reset() {
		particleQuads.clear();
		currentParticle = null;
	}

	void setCurrent(@Nullable Object particle) {
		currentParticle = particle;
	}

	void onQuad(Object renderState, Object layer, Function<Object, SubmitKey> keyForParticle) {
		SubmitKey key = currentParticle == null ? null : keyForParticle.apply(currentParticle);
		particleQuads.computeIfAbsent(renderState, ignored -> new IdentityHashMap<>())
			.computeIfAbsent(layer, ignored -> new ArrayList<>())
			.add(key);
	}

	VertexConsumer wrapLayer(@Nullable FrameGeometry frame, Object renderState, Object layer, VertexConsumer builder) {
		Map<Object, List<SubmitKey>> layers = particleQuads.get(renderState);
		List<SubmitKey> quads = layers == null ? null : layers.get(layer);
		if (frame == null || quads == null) {
			return builder;
		}
		return new RecordingVertexConsumer(builder, RenderSystem.getModelViewMatrixCopy(), new ParticleQuadSelector(frame, quads));
	}

	/** Sends every group of four vertices to the record of the particle that emitted that quad. */
	private static final class ParticleQuadSelector implements RecordingVertexConsumer.RecordSelector {
		private final FrameGeometry frame;
		private final List<SubmitKey> quads;
		private int vertex;
		private @Nullable GeometryRecord current;

		private ParticleQuadSelector(FrameGeometry frame, List<SubmitKey> quads) {
			this.frame = frame;
			this.quads = quads;
		}

		@Override
		public @Nullable GeometryRecord nextVertex() {
			if (vertex % 4 == 0) {
				current = startQuad(vertex / 4);
			}
			vertex++;
			return current;
		}

		private @Nullable GeometryRecord startQuad(int quad) {
			SubmitKey key = quad < quads.size() ? quads.get(quad) : null;
			if (key == null) {
				return null;
			}
			GeometryRecord record = frame.recordFor(key);
			record.beginSegment(PrimitiveTopology.QUADS);
			return record;
		}
	}
}
