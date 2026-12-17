package io.github.mattserra06.ai.toolresult;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.IntFunction;

import tools.jackson.core.TokenStreamFactory;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.cfg.JsonNodeFeature;
import tools.jackson.databind.json.JsonMapper;

import org.springframework.ai.tokenizer.TokenCountEstimator;

/**
 * Measures the actual JSON returned to the model, including escapes, cursor and
 * reference.
 */
final class ToolResultText {

	static final JsonMapper JSON = JsonMapper
		.builder(JsonFactory.builder().disable(TokenStreamFactory.Feature.CHARSET_DETECTION).build())
		.enable(JsonNodeFeature.USE_BIG_DECIMAL_FOR_FLOATS)
		.disable(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES)
		.build();

	static final String UNAVAILABLE = JSON.writeValueAsString(Map.of("truncated", true, "recoverable", false));

	private final ToolResultTokenCounter counter;

	ToolResultText(TokenCountEstimator estimator) {
		this.counter = new ToolResultTokenCounter(estimator);
	}

	boolean usesJTokkit() {
		return this.counter.usesJTokkit();
	}

	int count(String text) {
		return this.counter.count(text);
	}

	ToolResultTokenCounter.Estimate estimate(String text, int limit) {
		return this.counter.estimate(text, limit);
	}

	boolean canReuse(ToolResultTokenCounter.Estimate estimate, String original, String next) {
		return this.counter.canReuse(estimate, original, next);
	}

	Measured measure(String value) {
		return new Measured(value, count(value));
	}

	Measured preview(String text, ToolResultTokenCounter.Estimate estimate, UUID reference, int budget,
			Measured compact) {
		if (budget <= compact.tokens()) {
			return compact;
		}
		Map<String, Object> fields = new LinkedHashMap<>();
		fields.put("truncated", true);
		if (estimate.countedChars() < text.length()) {
			fields.put("estimatedTokensAtLeast", estimate.tokens());
			fields.put("countedChars", estimate.countedChars());
		}
		else {
			fields.put("estimatedTokens", estimate.tokens());
		}
		if (reference != null) {
			fields.put("ref", reference.toString());
			fields.put("read", ReadToolResultCallback.NAME);
			fields.put("grep", GrepToolResultCallback.NAME);
		}
		else {
			fields.put("recoverable", false);
		}
		return fit(text.length(), budget, length -> {
			int head = boundary(text, (length + 1) / 2);
			int tail = Math.max(head, boundary(text, text.length() - length / 2));
			fields.put("preview", text.substring(0, head) + " … " + text.substring(tail));
			return JSON.writeValueAsString(fields);
		}).orElse(compact);
	}

	Page renderPage(String text, int offset, int budget) {
		var result = fit(text.length(), budget, length -> {
			int end = boundary(text, length);
			var fields = new LinkedHashMap<String, Object>();
			fields.put("offset", offset);
			fields.put("content", text.substring(0, end));
			if (end < text.length()) {
				fields.put("nextOffset", offset + end);
			}
			return JSON.writeValueAsString(fields);
		});
		return result.map(fit -> new Page(fit.value(), boundary(text, fit.length()), fit.tokens()))
			.orElseGet(() -> new Page(error("Token budget too small"), 0, -1));
	}

	record Page(String json, int consumed, int tokens) {
	}

	static String reference(UUID ref) {
		return JSON.writeValueAsString(Map.of("ref", ref.toString(), "read", ReadToolResultCallback.NAME));
	}

	static String error(String message) {
		return JSON.writeValueAsString(Map.of("error", message));
	}

	// Limit the first candidate even for a gigantic single line. Each retry strictly
	// shrinks it.
	private Optional<Measured> fit(int available, int budget, IntFunction<String> render) {
		int length = (int) Math.min(available, 4L * budget);
		while (true) {
			Measured candidate = measure(render.apply(length));
			if (candidate.tokens() <= budget) {
				return Optional.of(new Measured(candidate.value(), candidate.tokens(), length));
			}
			if (length <= 2) {
				return Optional.empty();
			}
			length = Math.max(2, (int) (length * 0.9 * budget / candidate.tokens()));
		}
	}

	private static int boundary(String text, int offset) {
		return offset > 0 && offset < text.length()
				&& Character.isSurrogatePair(text.charAt(offset - 1), text.charAt(offset)) ? offset - 1 : offset;
	}

	record Measured(String value, int tokens, int length) {
		Measured(String value, int tokens) {
			this(value, tokens, 0);
		}
	}

}
