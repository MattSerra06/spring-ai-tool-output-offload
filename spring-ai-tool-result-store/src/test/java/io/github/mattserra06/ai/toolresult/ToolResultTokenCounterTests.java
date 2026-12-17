package io.github.mattserra06.ai.toolresult;

import org.junit.jupiter.api.Test;
import org.springframework.ai.tokenizer.JTokkitTokenCountEstimator;

import static org.assertj.core.api.Assertions.assertThat;

class ToolResultTokenCounterTests {

	private static final JTokkitTokenCountEstimator ESTIMATOR = new JTokkitTokenCountEstimator();

	private final ToolResultText text = new ToolResultText(ESTIMATOR);

	@Test
	void keepsSupplementaryCharactersIntactAcrossWindows() {
		String first = "x".repeat(ToolResultTokenCounter.WINDOW - 1);
		String second = "🚀" + " y".repeat(100);
		assertThat(this.text.count(first + second)).isEqualTo(ESTIMATOR.estimate(first) + ESTIMATOR.estimate(second));
	}

	@Test
	void stopsAtTheFirstUnicodeSafeWindowBoundaryStrictlyOverTheLimit() {
		String first = " x".repeat(ToolResultTokenCounter.WINDOW / 2);
		String second = " y".repeat(ToolResultTokenCounter.WINDOW / 2 - 1) + "a";
		String input = first + second + "🚀tail";
		var estimate = this.text.estimate(input, ESTIMATOR.estimate(first));
		assertThat(estimate.countedChars()).isEqualTo(first.length() + second.length());
		assertThat(estimate.tokens()).isEqualTo(ESTIMATOR.estimate(first) + ESTIMATOR.estimate(second));
	}

	@Test
	void reusesOnlyMatchingCompleteInputsOrMatchingWindowBoundaries() {
		String first = " x".repeat(ToolResultTokenCounter.WINDOW / 2 - 1) + "a";
		String input = first + "🚀 one";
		var full = this.text.estimate(first, 400);
		assertThat(this.text.canReuse(full, first, new String(first))).isTrue();
		assertThat(this.text.canReuse(full, first, input)).isFalse();

		String oneLeft = first + "ab";
		var shortTail = this.text.estimate(oneLeft, 400);
		assertThat(shortTail.countedChars()).isEqualTo(oneLeft.length() - 1);
		assertThat(this.text.canReuse(shortTail, oneLeft, new String(oneLeft))).isTrue();

		var partial = this.text.estimate(input, 400);
		assertThat(this.text.canReuse(partial, input, first + "🚀 two")).isTrue();
		assertThat(this.text.canReuse(partial, input, first + "b two")).isFalse();
		assertThat(this.text.canReuse(partial, input, first + "\uD83D")).isFalse();
		assertThat(this.text.canReuse(partial, input, first)).isFalse();
	}

	@Test
	void handlesReservedLiteralsInLaterWindows() {
		String first = "x".repeat(ToolResultTokenCounter.WINDOW);
		String second = "🚀<|endoftext|>東京";
		assertThat(this.text.count(first + second)).isEqualTo(ESTIMATOR.estimate(first) + this.text.count(second));
	}

	@Test
	void countsLargeUnbrokenInputInWindows() {
		String alphabet = "abcdefghijklmnopqrstuvwxyz";
		String input = alphabet.repeat(100_000);
		int expected = ESTIMATOR.estimate(alphabet) * 100_000;
		assertThat(this.text.count(input)).isBetween(expected - 500, expected + 500);
	}

	@Test
	void passesTheWholeInputToCustomEstimatorsEvenWhenTheyExtendJTokkit() {
		String input = "🚀".repeat(ToolResultTokenCounter.WINDOW);
		var estimator = new JTokkitTokenCountEstimator() {
			@Override
			public int estimate(String text) {
				assertThat(text).isSameAs(input);
				return 17;
			}
		};
		var estimate = new ToolResultText(estimator).estimate(input, 10);
		assertThat(estimate.tokens()).isEqualTo(17);
		assertThat(estimate.countedChars()).isEqualTo(input.length());
	}

}
