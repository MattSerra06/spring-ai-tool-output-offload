package io.github.mattserra06.ai.toolresult;

import com.fasterxml.jackson.annotation.JsonInclude;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;

/**
 * Bounded line context for literal matches. The store and scanner supply the same window
 * around the literal. Only this class interprets line breaks, so the two paths produce
 * identical offsets and excerpts.
 */
record GrepContext(int before, int after, boolean allowEscapedLines) {

	static final GrepContext NONE = new GrepContext(0, 0, false);

	private static final int MAX_LINES = 5;

	private static final int MAX_CONTEXT_CHARS_PER_SIDE = 512;

	private static final int SNIPPET_LENGTH = 96;

	static GrepContext from(JsonNode args) {
		int before = lines(args.path("before"));
		int after = lines(args.path("after"));
		return before == 0 && after == 0 ? NONE : new GrepContext(before, after, true);
	}

	private static int lines(JsonNode value) {
		if (value.isMissingNode() || value.isNull()) {
			return 0;
		}
		if (!value.isIntegralNumber() || !value.canConvertToInt() || value.intValue() < 0
				|| value.intValue() > MAX_LINES) {
			throw new IllegalArgumentException("Expected before and after to be integers from 0 to " + MAX_LINES);
		}
		return value.intValue();
	}

	GrepContext decoded() {
		return hasContext() ? new GrepContext(this.before, this.after, false) : NONE;
	}

	private boolean hasContext() {
		return this.before > 0 || this.after > 0;
	}

	int prefixLength() {
		return hasContext() ? MAX_CONTEXT_CHARS_PER_SIDE : 0;
	}

	int excerptLength(int queryLength) {
		return hasContext() ? queryLength + MAX_CONTEXT_CHARS_PER_SIDE : SNIPPET_LENGTH;
	}

	Excerpt excerpt(int offset, String window, int hit, int queryLength) {
		if (!hasContext()) {
			return new Excerpt(offset, window, null);
		}
		// Spring AI can serialize a multiline tool string as one JSON string.
		// Preserve the original characters and offsets, including JSON escapes.
		boolean escaped = this.allowEscapedLines && window.indexOf('\n') < 0;
		int start = hit;
		int end = hit + queryLength;
		for (int lines = this.before; start > 0;) {
			start--;
			if (lineBreak(window, start, escaped) && lines-- == 0) {
				start += escaped ? 2 : 1;
				break;
			}
		}
		for (int lines = this.after; end < window.length(); end++) {
			if (lineBreak(window, end, escaped) && lines-- == 0) {
				if (end > hit + queryLength && window.charAt(end - 1) == '\r') {
					end--;
				}
				else if (escaped && end >= hit + queryLength + 2 && escapeAt(window, end - 2, "\\r")) {
					end -= 2;
				}
				break;
			}
		}
		// A literal can itself begin on the 'n' in an escaped newline.
		start = Math.min(start, hit);
		return new Excerpt(offset, window.substring(start, end), offset - (hit - start));
	}

	private static boolean lineBreak(String window, int at, boolean escaped) {
		if (!escaped) {
			return window.charAt(at) == '\n';
		}
		return escapeAt(window, at, "\\n");
	}

	private static boolean escapeAt(String window, int at, String escape) {
		if (!window.startsWith(escape, at)) {
			return false;
		}
		int previous = at - 1;
		while (previous >= 0 && window.charAt(previous) == '\\') {
			previous--;
		}
		return (at - previous) % 2 == 1;
	}

	/** The literal offset remains usable by read even when the excerpt starts earlier. */
	@JsonInclude(JsonInclude.Include.NON_NULL)
	record Excerpt(int offset, String content, @Nullable Integer contentOffset) {

		// Drop distant context first. If even the literal cannot fit, keep its start.
		Excerpt shorter(int queryLength) {
			int length = this.content.length() / 2;
			// A long literal may be cheaper than a few highly escaped characters.
			// Measure it alone before splitting it across the excerpt boundary.
			if (this.contentOffset != null && this.content.length() > queryLength) {
				length = Math.max(length, queryLength);
			}
			int hit = this.contentOffset == null ? 0 : this.offset - this.contentOffset;
			int start = Math.max(0, hit - Math.max(0, length - queryLength) / 2);
			int end = Math.min(this.content.length(), start + length);
			if (start > 0 && Character.isLowSurrogate(this.content.charAt(start))) {
				start++;
			}
			if (end > start && Character.isHighSurrogate(this.content.charAt(end - 1))) {
				end--;
			}
			return new Excerpt(this.offset, this.content.substring(start, end),
					this.contentOffset == null ? null : this.contentOffset + start);
		}

	}

}
