package mod.kelvinlby.opencrafter.client.vision.model;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The exact matrices a captured frame was rendered with, published in the frame meta so depth and
 * scene flow can be turned into 3D points: OpenGL conventions (view space x right, y up, looking
 * down -z), column-major 16 floats.
 *
 * @param projection     world projection including view bobbing and screen effects
 * @param handProjection first-person hand projection (its own field of view)
 * @param viewRotation   world-to-view rotation (camera position excluded)
 */
public record CameraMatrices(float[] projection, float[] handProjection, float[] viewRotation) {
	public void putInto(Map<String, Object> camera) {
		camera.put("projection", list(projection));
		camera.put("hand_projection", list(handProjection));
		camera.put("view_rotation", list(viewRotation));
	}

	private static List<Double> list(float[] values) {
		List<Double> list = new ArrayList<>(values.length);
		for (float value : values) {
			list.add((double) value);
		}
		return list;
	}
}
