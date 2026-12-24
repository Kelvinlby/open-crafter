package mod.kelvinlby.opencrafter.api;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;

/** Typed, validating view over a request's argument map. */
public final class Args {
	private static final BigInteger MIN_LONG = BigInteger.valueOf(Long.MIN_VALUE);
	private static final BigInteger MAX_LONG = BigInteger.valueOf(Long.MAX_VALUE);
	/** Smallest double strictly above {@link Long#MAX_VALUE} ({@code 2^63}). */
	private static final double EXCLUSIVE_MAX_LONG_DOUBLE = 0x1p63;

	private final Map<String, Object> values;

	public Args(Map<String, Object> values) {
		this.values = values == null ? Map.of() : values;
	}

	public Map<String, Object> raw() {
		return values;
	}

	public boolean has(String key) {
		return values.get(key) != null;
	}

	public Object require(String key) {
		Object value = values.get(key);
		if (value == null) {
			throw new IllegalArgumentException("Missing argument: " + key);
		}
		return value;
	}

	public String string(String key) {
		return cast(key, require(key), String.class);
	}

	public String string(String key, String fallback) {
		return has(key) ? string(key) : fallback;
	}

	public double number(String key) {
		double value = cast(key, require(key), Number.class).doubleValue();
		if (!Double.isFinite(value)) {
			throw new IllegalArgumentException("Argument '" + key + "' must be finite");
		}
		return value;
	}

	public double number(String key, double fallback) {
		return has(key) ? number(key) : fallback;
	}

	public int integer(String key) {
		long value = exactIntegral(key, cast(key, require(key), Number.class));
		if (value < Integer.MIN_VALUE || value > Integer.MAX_VALUE) {
			throw new IllegalArgumentException("Argument '" + key + "' is out of int range");
		}
		return (int) value;
	}

	public int integer(String key, int fallback) {
		return has(key) ? integer(key) : fallback;
	}

	public long longValue(String key, long fallback) {
		return has(key) ? exactIntegral(key, cast(key, require(key), Number.class)) : fallback;
	}

	public boolean bool(String key) {
		return cast(key, require(key), Boolean.class);
	}

	public boolean bool(String key, boolean fallback) {
		return has(key) ? bool(key) : fallback;
	}

	public List<?> list(String key) {
		return cast(key, require(key), List.class);
	}

	@SuppressWarnings("unchecked")
	public Args map(String key) {
		return new Args(cast(key, require(key), Map.class));
	}

	private static long exactIntegral(String key, Number number) {
		if (number instanceof Byte || number instanceof Short || number instanceof Integer || number instanceof Long) {
			return number.longValue();
		}
		if (number instanceof BigInteger big) {
			if (big.compareTo(MIN_LONG) < 0 || big.compareTo(MAX_LONG) > 0) {
				throw new IllegalArgumentException("Argument '" + key + "' is out of long range");
			}
			return big.longValue();
		}
		double value = number.doubleValue();
		if (!Double.isFinite(value) || Math.rint(value) != value) {
			throw new IllegalArgumentException("Argument '" + key + "' must be an integer");
		}
		if (value < Long.MIN_VALUE || value >= EXCLUSIVE_MAX_LONG_DOUBLE) {
			throw new IllegalArgumentException("Argument '" + key + "' is out of long range");
		}
		return (long) value;
	}

	private static <T> T cast(String key, Object value, Class<T> type) {
		if (!type.isInstance(value)) {
			throw new IllegalArgumentException("Argument '" + key + "' must be " + type.getSimpleName());
		}
		return type.cast(value);
	}
}
