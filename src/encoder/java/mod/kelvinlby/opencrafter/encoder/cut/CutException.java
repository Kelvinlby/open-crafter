package mod.kelvinlby.opencrafter.encoder.cut;

import java.io.IOException;

/**
 * Thrown whenever cutting encounters any corrupt, unknown, ambiguous, or unverifiable state.
 * Callers must treat this as fatal for the affected source recording and leave the original untouched.
 */
public final class CutException extends IOException {
	public CutException(String message) {
		super(message);
	}

	public CutException(String message, Throwable cause) {
		super(message, cause);
	}
}
