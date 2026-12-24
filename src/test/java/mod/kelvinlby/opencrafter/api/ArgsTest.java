package mod.kelvinlby.opencrafter.api;

import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ArgsTest {
	@Test
	void nullMapIsTreatedAsEmpty() {
		Args args = new Args(null);
		assertTrue(args.raw().isEmpty());
		assertFalse(args.has("x"));
		assertEquals("fallback", args.string("x", "fallback"));
		assertEquals(3.5, args.number("x", 3.5));
		assertEquals(7, args.integer("x", 7));
		assertEquals(99L, args.longValue("x", 99L));
		assertTrue(args.bool("x", true));
	}

	@Test
	void parsesValidTypedValues() {
		Args args = new Args(Map.of(
			"s", "hello",
			"d", 12.5,
			"i", 42,
			"integralDouble", 5.0,
			"l", 123_456_789_012L,
			"b", true,
			"list", List.of(1, 2),
			"nested", Map.of("k", "v")
		));
		assertEquals("hello", args.string("s"));
		assertEquals(12.5, args.number("d"));
		assertEquals(42, args.integer("i"));
		assertEquals(5, args.integer("integralDouble"));
		assertEquals(123_456_789_012L, args.longValue("l", 0L));
		assertTrue(args.bool("b"));
		assertEquals(List.of(1, 2), args.list("list"));
		assertEquals("v", args.map("nested").string("k"));
	}

	@Test
	void numberRejectsNonFiniteValuesAndWrongTypes() {
		Args args = new Args(Map.of(
			"nan", Double.NaN,
			"inf", Double.POSITIVE_INFINITY,
			"negInf", Float.NEGATIVE_INFINITY,
			"text", "3.14"
		));
		assertThrows(IllegalArgumentException.class, () -> args.number("nan"));
		assertThrows(IllegalArgumentException.class, () -> args.number("inf"));
		assertThrows(IllegalArgumentException.class, () -> args.number("negInf"));
		assertThrows(IllegalArgumentException.class, () -> args.number("text"));
		assertThrows(IllegalArgumentException.class, () -> args.number("missing"));
	}

	@Test
	void integerAndLongRejectFractionalNonFiniteAndOutOfRangeValues() {
		Map<String, Object> raw = new HashMap<>();
		raw.put("frac", 1.9);
		raw.put("negFrac", -0.1);
		raw.put("nan", Double.NaN);
		raw.put("inf", Double.POSITIVE_INFINITY);
		raw.put("tooBigForInt", (long) Integer.MAX_VALUE + 1L);
		raw.put("tooSmallForInt", (long) Integer.MIN_VALUE - 1L);
		raw.put("tooBigForLongDouble", (double) Long.MAX_VALUE);
		raw.put("tooBigBigInt", BigInteger.valueOf(Long.MAX_VALUE).add(BigInteger.ONE));
		raw.put("validBigInt", BigInteger.valueOf(12345L));
		Args args = new Args(raw);

		assertThrows(IllegalArgumentException.class, () -> args.integer("frac"));
		assertThrows(IllegalArgumentException.class, () -> args.integer("negFrac"));
		assertThrows(IllegalArgumentException.class, () -> args.integer("nan"));
		assertThrows(IllegalArgumentException.class, () -> args.integer("inf"));
		assertThrows(IllegalArgumentException.class, () -> args.integer("tooBigForInt"));
		assertThrows(IllegalArgumentException.class, () -> args.integer("tooSmallForInt"));

		assertThrows(IllegalArgumentException.class, () -> args.longValue("frac", 0L));
		assertThrows(IllegalArgumentException.class, () -> args.longValue("nan", 0L));
		assertThrows(IllegalArgumentException.class, () -> args.longValue("inf", 0L));
		assertThrows(IllegalArgumentException.class, () -> args.longValue("tooBigForLongDouble", 0L));
		assertThrows(IllegalArgumentException.class, () -> args.longValue("tooBigBigInt", 0L));

		assertEquals(12345L, args.longValue("validBigInt", 0L));
		assertEquals(12345, args.integer("validBigInt"));
	}
}
