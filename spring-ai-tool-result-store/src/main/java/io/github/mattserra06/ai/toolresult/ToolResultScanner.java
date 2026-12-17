package io.github.mattserra06.ai.toolresult;

import java.io.IOException;
import java.io.Reader;
import java.util.function.BiConsumer;

/**
 * Scans UTF-8 results without retaining a whole line or result. Public offsets count
 * UTF-16 units. The byte position is only used to resume a scan in the store.
 */
final class ToolResultScanner {

	static final int CHECKPOINT_INTERVAL = 64 * 1024;

	private final Reader source;

	private final BiConsumer<Integer, Long> checkpoint;

	private final char[] buffer = new char[16384];

	private final StringBuilder window = new StringBuilder();

	private int start;

	private int lookBehind;

	private int offset;

	private long byteOffset;

	private boolean exhausted;

	ToolResultScanner(Reader source, int offset, long byteOffset) {
		this(source, offset, byteOffset, null);
	}

	ToolResultScanner(Reader source, int offset, long byteOffset, BiConsumer<Integer, Long> checkpoint) {
		this.source = source;
		this.checkpoint = checkpoint;
		this.offset = offset;
		this.byteOffset = byteOffset;
	}

	/** Retain a bounded prefix across buffer refills, including during seek. */
	void retainPrefix(int length) {
		this.lookBehind = length;
	}

	String preceding() {
		int from = Math.max(0, this.start - this.lookBehind);
		if (from < this.start && Character.isLowSurrogate(this.window.charAt(from))) {
			from++;
		}
		return this.window.substring(from, this.start);
	}

	int offset() {
		return this.offset;
	}

	long byteOffset() {
		return this.byteOffset;
	}

	boolean seek(int target) throws IOException {
		while (this.offset < target && hasMore()) {
			int count = Math.min(target - this.offset, available());
			if (Character.isHighSurrogate(this.window.charAt(this.start + count - 1))) {
				if (this.offset + count == target) {
					return false;
				}
				count++;
				fill(count);
				if (available() < count) {
					return false;
				}
			}
			advance(count);
		}
		return this.offset == target;
	}

	boolean hasMore() throws IOException {
		fill(1);
		return available() > 0;
	}

	int endAfter(int scanChars) {
		return (int) Math.min(Integer.MAX_VALUE, (long) this.offset + scanChars);
	}

	boolean find(String query, int endExclusive) throws IOException {
		return find(new Literal(query), endExclusive);
	}

	// Keep query.length() - 1 units across chunks to cover boundary matches.
	boolean find(Literal literal, int endExclusive) throws IOException {
		int length = literal.query.length();
		while (this.offset < endExclusive) {
			fill(length);
			if (available() < length) {
				advance(available());
				return false;
			}
			int count = Math.min(endExclusive - this.offset, available() - length + 1);
			int match = literal.indexOf(this.window, this.start, count);
			if (match >= 0) {
				advance(match - this.start);
				return true;
			}
			if (Character.isHighSurrogate(this.window.charAt(this.start + count - 1))) {
				// Valid literal matches cannot begin on a low surrogate.
				fill(count + 1);
				if (available() > count) {
					count++;
				}
			}
			advance(count);
		}
		return false;
	}

	String peek(int length) throws IOException {
		fill(length);
		int end = this.start + Math.min(length, available());
		if (end > this.start && Character.isHighSurrogate(this.window.charAt(end - 1))) {
			end--;
		}
		return this.window.substring(this.start, end);
	}

	void advance(int count) {
		while (this.checkpoint != null) {
			int step = CHECKPOINT_INTERVAL - this.offset % CHECKPOINT_INTERVAL;
			if (step > count) {
				break;
			}
			// A checkpoint must be a valid starting point for the UTF-8 decoder.
			if (Character.isHighSurrogate(this.window.charAt(this.start + step - 1))) {
				step++;
			}
			consume(step);
			this.checkpoint.accept(this.offset, this.byteOffset);
			count -= step;
		}
		consume(count);
	}

	private void consume(int count) {
		this.byteOffset += utf8Length(this.window, this.start, count);
		this.offset += count;
		this.start += count;
	}

	// Both ends of the span must be code point boundaries.
	static long utf8Length(CharSequence text, int start, int count) {
		long bytes = count;
		for (int i = start; i < start + count; i++) {
			char ch = text.charAt(i);
			if (ch >= 0x80) {
				// Each half of a supplementary code point contributes two bytes.
				bytes += ch < 0x800 || Character.isSurrogate(ch) ? 1 : 2;
			}
		}
		return bytes;
	}

	private int available() {
		return this.window.length() - this.start;
	}

	private void fill(int length) throws IOException {
		if (available() >= length || this.exhausted) {
			return;
		}
		int retained = Math.min(this.lookBehind, this.start);
		this.window.delete(0, this.start - retained);
		this.start = retained;
		while (available() < length) {
			int count = this.source.read(this.buffer);
			if (count < 0) {
				this.exhausted = true;
				break;
			}
			this.window.append(this.buffer, 0, count);
		}
	}

	// Grep reuses a literal for up to twenty matches on one page.
	static final class Literal {

		// A short suffix is cheap to check even if every candidate shares
		// a long prefix with the query.
		private static final int SUFFIX_LENGTH = 8;

		private static final int SHORT_QUERY_LIMIT = 32;

		private final String query;

		private final String suffix;

		private int[] prefix;

		Literal(String query) {
			this.query = query;
			this.suffix = query.substring(Math.max(0, query.length() - SUFFIX_LENGTH));
		}

		private int indexOf(StringBuilder window, int start, int count) {
			int end = start + count + this.query.length() - 1;
			// StringBuilder.indexOf scans to the end of the buffer. Use it only
			// when all candidates fit inside the scan limit.
			if (end == window.length()) {
				int skip = this.query.length() - this.suffix.length();
				if (skip > 0) {
					// No full match can precede the first matching suffix.
					start = window.indexOf(this.suffix, start + skip) - skip;
					if (start < 0) {
						return -1;
					}
				}
				if (this.query.length() <= SHORT_QUERY_LIMIT) {
					return window.indexOf(this.query, start);
				}
			}
			return indexOfKmp(window, start, end);
		}

		// Build the Knuth-Morris-Pratt table only if a window needs it.
		private int indexOfKmp(StringBuilder window, int start, int end) {
			if (this.prefix == null) {
				this.prefix = new int[this.query.length()];
				for (int i = 1; i < this.query.length(); i++) {
					this.prefix[i] = extendMatch(this.prefix[i - 1], this.query.charAt(i));
				}
			}
			int matched = 0;
			for (int i = start; i < end; i++) {
				matched = extendMatch(matched, window.charAt(i));
				if (matched == this.query.length()) {
					return i + 1 - matched;
				}
			}
			return -1;
		}

		private int extendMatch(int matched, char ch) {
			while (matched > 0 && this.query.charAt(matched) != ch) {
				matched = this.prefix[matched - 1];
			}
			return this.query.charAt(matched) == ch ? matched + 1 : matched;
		}

	}

}
