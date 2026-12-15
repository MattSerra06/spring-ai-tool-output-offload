package io.github.mattserra06.ai.toolresult;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.IntFunction;

import tools.jackson.databind.cfg.JsonNodeFeature;
import tools.jackson.databind.json.JsonMapper;

import org.springframework.ai.tokenizer.TokenCountEstimator;

/**
 * Measures the actual JSON returned to the model, including escapes, cursor and
 * reference.
 */
final class ToolResultText {

	static final JsonMapper JSON = JsonMapper.builder()
		.enable(JsonNodeFeature.USE_BIG_DECIMAL_FOR_FLOATS)
		.disable(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES)
		.build();

	static final String UNAVAILABLE = JSON.writeValueAsString(Map.of("truncated", true, "recoverable", false));

	private final TokenCountEstimator estimator;

	ToolResultText(TokenCountEstimator estimator) {
		this.estimator = estimator;
	}

	int count(String text) {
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

	Measured measure(String value) {
		return new Measured(value, count(value));
	}

	Measured preview(String text, int originalTokens, UUID reference, int budget, Measured compact) {
		if (budget <= compact.tokens()) {
			return compact;
		}
		Map<String, Object> fields = new LinkedHashMap<>();
		fields.put("truncated", true);
		fields.put("estimatedTokens", originalTokens);
		if (reference != null) {
			fields.put("ref", reference.toString());
			fields.put("read", ReadToolResultCallback.NAME);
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

	String page(String text, int offset, String query, int budget) {
		if (offset < 0 || offset > text.length() || offset != boundary(text, offset)) {
			return error("Invalid offset");
		}
		int start = query.isEmpty() ? offset : text.indexOf(query, offset);
		int matchEnd = start + query.length();
		if (start < 0 || start != boundary(text, start) || matchEnd != boundary(text, matchEnd)) {
			return error("No match");
		}
		return renderPage(text, start, start, budget).json();
	}

	// start indexes the supplied window. offset indexes the original text.
	Page renderPage(String text, int start, int offset, int budget) {
		var result = fit(text.length() - start, budget, length -> {
			int end = boundary(text, start + length);
			var fields = new LinkedHashMap<String, Object>();
			fields.put("offset", offset);
			fields.put("content", text.substring(start, end));
			if (end < text.length()) {
				fields.put("nextOffset", offset + (end - start));
			}
			return JSON.writeValueAsString(fields);
		});
		return result.map(fit -> new Page(fit.value(), boundary(text, start + fit.length()) - start))
			.orElseGet(() -> new Page(error("Token budget too small"), 0));
	}

	record Page(String json, int consumed) {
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
