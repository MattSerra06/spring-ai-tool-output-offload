package io.github.mattserra06.ai.toolresult;

import java.util.List;
import java.util.Optional;

import org.springframework.util.Assert;

/**
 * Optional acceleration for literal searches on immutable, single-byte UTF-8 results.
 * Stores that implement only {@link ToolResultStore} use the streaming scanner.
 * <p>
 * The caller knows the original Java string length. A store can compare it with the UTF-8
 * byte length to verify that byte and UTF-16 offsets coincide. A mismatch requires the
 * streaming scanner, even for an ASCII query.
 *
 * @see ToolResultStore#openStream(ToolResultKey, long)
 */
public interface SearchableToolResultStore extends ToolResultStore {

	/**
	 * Find non-overlapping matches in order, starting at the requested offset. Check the
	 * key and expiry on every invocation. Only the start of a match must fall within the
	 * scan window. Excerpts may extend beyond it. Return every match up to the requested
	 * count and fill each excerpt through its limit or EOF. If a stricter store limit
	 * prevents that, return an empty optional so that pagination never silently skips
	 * data.
	 * @param key the scoped storage key
	 * @param request the literal and the bounds of this search
	 * @return a present list (possibly empty) for a completed search, or an empty
	 * optional to use the ordinary stream path, including for unavailable results
	 */
	Optional<List<Match>> search(ToolResultKey key, SearchRequest request);

	/**
	 * Find matches as in {@link #search(ToolResultKey, SearchRequest)}, additionally
	 * including a bounded prefix in each excerpt. Match offsets still point at the
	 * literal. Content starts at {@code max(0, offset - precedingChars)} and extends
	 * through the ordinary excerpt. Stores without this capability use streaming.
	 * @param key the scoped storage key
	 * @param request the literal and the bounds of this search
	 * @param precedingChars maximum UTF-16 units before each match
	 * @return matching excerpts, or an empty optional to use the streaming scanner
	 */
	default Optional<List<Match>> searchWithContext(ToolResultKey key, SearchRequest request, int precedingChars) {
		return Optional.empty();
	}

	/**
	 * Search bounds in UTF-16 units. The result length is a request-local hint from a
	 * successful save, never supplied by the model.
	 *
	 * @param query nonempty, case-sensitive literal
	 * @param offset first permitted match position, zero-based
	 * @param resultLength original result length
	 * @param maxScanChars maximum number of candidate starting positions
	 * @param maxMatches maximum number of non-overlapping matches
	 * @param excerptLength maximum length of each excerpt, starting at the match
	 */
	record SearchRequest(String query, int offset, int resultLength, int maxScanChars, int maxMatches,
			int excerptLength) {

		/** Validate the literal, offset and search bounds. */
		public SearchRequest {
			Assert.hasLength(query, "A nonempty literal is required");
			Assert.isTrue(offset >= 0 && offset <= resultLength, "Offset outside result");
			Assert.isTrue(maxScanChars > 0 && maxMatches > 0 && excerptLength > 0, "Search limits must be positive");
		}

		/**
		 * Compute the scan boundary without overflowing near the end of a result.
		 * @return the first excluded position, capped at {@link Integer#MAX_VALUE}
		 */
		public int endExclusive() {
			return (int) Math.min(Integer.MAX_VALUE, (long) this.offset + this.maxScanChars);
		}

	}

	/**
	 * A literal match and its excerpt.
	 *
	 * @param offset zero-based position in the original result
	 * @param content excerpt through its limit or end of result, including the requested
	 * prefix for {@code searchWithContext}
	 */
	record Match(int offset, String content) {
	}

}
