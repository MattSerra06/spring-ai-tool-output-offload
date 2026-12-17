package io.github.mattserra06.ai.toolresult;

import org.springframework.ai.tokenizer.JTokkitTokenCountEstimator;
import org.springframework.ai.tokenizer.TokenCountEstimator;

/**
 * Bounds the working set of JTokkit on long unbroken input. Token merges spanning a
 * window boundary can make the sum differ slightly from a whole-string estimate.
 */
final class ToolResultTokenCounter {

	static final int WINDOW = 32 * 1024;

	private final TokenCountEstimator estimator;

	ToolResultTokenCounter(TokenCountEstimator estimator) {
		this.estimator = estimator;
	}

	boolean usesJTokkit() {
		return this.estimator.getClass() == JTokkitTokenCountEstimator.class;
	}

	boolean canReuse(Estimate estimate, String original, String next) {
		if (!usesJTokkit()) {
			return false;
		}
		int counted = estimate.countedChars();
		if (original.length() - counted < 2) {
			return original.equals(next);
		}
		// Compare only the measured prefix and two more units. A final window
		// shortened for a surrogate pair depends on both units after the cut.
		return next.regionMatches(0, original, 0, counted + 2);
	}

	int count(String text) {
		return estimate(text, Integer.MAX_VALUE).tokens();
	}

	Estimate estimate(String text, int limit) {
		// Subclasses may use non-additive estimates and need the entire input.
		if (text.length() <= WINDOW || !usesJTokkit()) {
			return new Estimate(countSpan(text), text.length());
		}
		long tokens = 0;
		int start = 0;
		while (text.length() - start > WINDOW) {
			int end = start + WINDOW;
			if (Character.isSurrogatePair(text.charAt(end - 1), text.charAt(end))) {
				end--;
			}
			tokens += countSpan(text.substring(start, end));
			// Each remaining window contributes a non-negative number of tokens.
			if (tokens > limit) {
				return new Estimate(Math.toIntExact(tokens), end);
			}
			start = end;
		}
		return new Estimate(Math.toIntExact(tokens + countSpan(text.substring(start))), text.length());
	}

	record Estimate(int tokens, int countedChars) {
	}

	private int countSpan(String text) {
		// JTokkit rejects reserved token literals even inside an ordinary tool result.
		// Count across separate spans without changing the displayed or stored text.
		try {
			return this.estimator.estimate(text);
		}
		catch (UnsupportedOperationException ex) {
			int marker = text.indexOf("<|");
			if (marker < 0) {
				throw ex;
			}
			int tokens = 0;
			int start = 0;
			while (marker >= 0) {
				tokens += this.estimator.estimate(text.substring(start, marker + 1));
				start = marker + 1;
				marker = text.indexOf("<|", start);
			}
			return tokens + this.estimator.estimate(text.substring(start));
		}
	}

}
