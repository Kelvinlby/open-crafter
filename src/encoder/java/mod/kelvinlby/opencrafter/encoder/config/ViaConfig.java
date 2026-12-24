package mod.kelvinlby.opencrafter.encoder.config;

import org.jspecify.annotations.Nullable;

/**
 * Protocol translation settings for non-native recordings (ViaVersion / ViaBackwards).
 *
 * <p>Embedded across encode, quality-filter, and labeling configs so every stage shares the same
 * optional translation policy.
 */
public final class ViaConfig {
	/** Enable Via translation when a recording's protocol differs from the native 26.3 protocol. */
	public boolean enabled = true;
	/** Maximum allowed share of untranslatable packets before rejecting a recording. */
	public double maxFailureShare = 0.001;
	/** Minimum absolute count of untranslatable packets allowed regardless of recording length. */
	public int minFailureAllowance = 10;
	/** Optional persistent cache directory for translated recordings; null uses stage default. */
	public @Nullable String cacheDir = null;

	public ViaConfig validated() {
		if (!Double.isFinite(maxFailureShare) || maxFailureShare < 0.0 || maxFailureShare > 1.0) {
			throw new IllegalArgumentException("via.maxFailureShare must be finite in [0, 1], got " + maxFailureShare);
		}
		if (minFailureAllowance < 0) {
			throw new IllegalArgumentException("via.minFailureAllowance must be >= 0, got " + minFailureAllowance);
		}
		return this;
	}

	/** Maximum untranslatable packets permitted for {@code packetsIn} input packets. */
	public double maxAllowedFailures(long packetsIn) {
		return Math.max(minFailureAllowance, packetsIn * maxFailureShare);
	}
}
