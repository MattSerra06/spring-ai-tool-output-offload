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

	// Bound the cost of repeated prefixes on the JDK's literal search path.
	private static final int SHORT_QUERY_LIMIT = 32;

	private final Reader source;

	private final BiConsumer<Integer, Long> checkpoint;

	private final char[] buffer = new char[16384];

	private final StringBuilder window = new StringBuilder();

	private int start;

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

	// Keep query.length() - 1 units across chunks to cover boundary matches.
	boolean find(String query, int endExclusive) throws IOException {
		int[] prefix = null;
		while (this.offset < endExclusive) {
			fill(query.length() + 1);
			if (available() < query.length()) {
				advance(available());
				return false;
			}
			int candidates = available() - query.length() + 1;
			int count = Math.min(endExclusive - this.offset, candidates);
			int match;
			// indexOf scans the whole buffer. Respect a scan limit inside it.
			if (query.length() <= SHORT_QUERY_LIMIT && count == candidates) {
				match = this.window.indexOf(query, this.start);
			}
			else {
				if (prefix == null) {
					prefix = prefixLengths(query);
				}
				match = indexOf(query, prefix, count);
			}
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

	// Knuth-Morris-Pratt avoids comparing long repeated prefixes at every position
	// when both the query and the result contain runs of the same character.
	private static int[] prefixLengths(String query) {
		int[] prefix = new int[query.length()];
		int matched = 0;
		for (int i = 1; i < query.length(); i++) {
			matched = extendMatch(query, prefix, matched, query.charAt(i));
			prefix[i] = matched;
		}
		return prefix;
	}

	private int indexOf(String query, int[] prefix, int count) {
		int end = this.start + count + query.length() - 1;
		int matched = 0;
		for (int i = this.start; i < end; i++) {
			matched = extendMatch(query, prefix, matched, this.window.charAt(i));
			if (matched == query.length()) {
				return i + 1 - matched;
			}
		}
		return -1;
	}

	private static int extendMatch(String query, int[] prefix, int matched, char ch) {
		while (matched > 0 && query.charAt(matched) != ch) {
			matched = prefix[matched - 1];
		}
		return query.charAt(matched) == ch ? matched + 1 : matched;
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
		long bytes = count;
		for (int i = this.start; i < this.start + count; i++) {
			char ch = this.window.charAt(i);
			if (ch >= 0x80) {
				// Each half of a supplementary code point contributes two bytes.
				bytes += ch < 0x800 || Character.isSurrogate(ch) ? 1 : 2;
			}
		}
		this.byteOffset += bytes;
		this.offset += count;
		this.start += count;
	}

	private int available() {
		return this.window.length() - this.start;
	}

	private void fill(int length) throws IOException {
		if (available() >= length || this.exhausted) {
			return;
		}
		this.window.delete(0, this.start);
		this.start = 0;
		while (available() < length) {
			int count = this.source.read(this.buffer);
			if (count < 0) {
				this.exhausted = true;
				break;
			}
			this.window.append(this.buffer, 0, count);
		}
	}

}
