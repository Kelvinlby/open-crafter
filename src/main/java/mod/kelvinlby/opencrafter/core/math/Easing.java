package mod.kelvinlby.opencrafter.core.math;

/** Easing curves on {@code [0, 1]}; inputs outside are clamped. */
public final class Easing {
	private static final int INVERSE_STEPS = 24;

	private Easing() {
	}

	public static double clamp01(double t) {
		return Math.max(0.0, Math.min(1.0, t));
	}

	/** Smoothstep: zero speed at both ends. */
	public static double smooth(double t) {
		double x = clamp01(t);
		return x * x * (3.0 - 2.0 * x);
	}

	/** Quadratic ease-out: fast start, gentle stop. */
	public static double outQuad(double t) {
		double x = 1.0 - clamp01(t);
		return 1.0 - x * x;
	}

	/** Cubic ease-out: sharper start and softer landing than {@link #outQuad}. */
	public static double outCubic(double t) {
		double x = 1.0 - clamp01(t);
		return 1.0 - x * x * x;
	}

	/** Cubic ease-in-out: accelerates from rest and decelerates back to rest. */
	public static double inOutCubic(double t) {
		double x = clamp01(t);
		if (x < 0.5) {
			return 4.0 * x * x * x;
		}
		double y = -2.0 * x + 2.0;
		return 1.0 - y * y * y / 2.0;
	}

	/** The {@code t} in {@code [0, 1]} with {@code smooth(t) == value}. */
	public static double inverseSmooth(double value) {
		double target = clamp01(value);
		double low = 0.0;
		double high = 1.0;
		for (int i = 0; i < INVERSE_STEPS; i++) {
			double mid = (low + high) / 2.0;
			if (smooth(mid) < target) {
				low = mid;
			} else {
				high = mid;
			}
		}
		return (low + high) / 2.0;
	}
}
