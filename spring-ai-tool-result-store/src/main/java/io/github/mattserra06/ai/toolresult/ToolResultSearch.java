package io.github.mattserra06.ai.toolresult;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import io.github.mattserra06.ai.toolresult.GrepContext.Excerpt;
import io.github.mattserra06.ai.toolresult.SearchableToolResultStore.Match;
import io.github.mattserra06.ai.toolresult.SearchableToolResultStore.SearchRequest;

/**
 * Renders literal matches from a stream or a searchable store. Both paths apply the same
 * token budget and resume before the first omitted grep match. A read with a query
 * returns a page starting at the first match.
 */
final class ToolResultSearch {

	private static final int MAX_MATCHES = 20;

	private final ToolResultText text;

	private final int pageTokens;

	private final int maxScanChars;

	ToolResultSearch(ToolResultText text, int pageTokens, int maxScanChars) {
		this.text = text;
		this.pageTokens = pageTokens;
		this.maxScanChars = maxScanChars;
	}

	Page search(ToolResultScanner scanner, String query, GrepContext context) throws IOException {
		int end = scanner.endAfter(this.maxScanChars);
		var matches = new ArrayList<Excerpt>();
		var positions = new LinkedHashMap<Integer, Long>();
		var literal = new ToolResultScanner.Literal(query);
		while (matches.size() < MAX_MATCHES && scanner.find(literal, end)) {
			positions.put(scanner.offset(), scanner.byteOffset());
			String prefix = scanner.preceding();
			String excerpt = scanner.peek(context.excerptLength(query.length()));
			matches.add(context.excerpt(scanner.offset(), prefix + excerpt, prefix.length(), query.length()));
			scanner.advance(query.length());
		}
		Integer next = scanner.hasMore() ? scanner.offset() : null;
		if (next != null) {
			positions.put(next, scanner.byteOffset());
		}
		return fit(matches, next, positions, query.length(), context);
	}

	Optional<Page> search(SearchableToolResultStore store, ToolResultKey key, String query, int offset, int length,
			boolean grep, GrepContext context) {
		int excerpt = grep ? context.excerptLength(query.length())
				: (int) Math.min(Integer.MAX_VALUE, 4L * this.pageTokens + 2);
		var request = new SearchRequest(query, offset, length, this.maxScanChars, grep ? MAX_MATCHES : 1, excerpt);
		int prefix = context.prefixLength();
		var result = prefix == 0 ? store.search(key, request) : store.searchWithContext(key, request, prefix);
		return result.map(matches -> {
			Integer next = continuation(request, matches);
			if (!grep) {
				return readFirst(matches, next);
			}
			var excerpts = new ArrayList<Excerpt>(matches.size());
			for (Match match : matches) {
				excerpts.add(context.excerpt(match.offset(), match.content(), Math.min(prefix, match.offset()),
						query.length()));
			}
			return fit(excerpts, next, Map.of(), query.length(), context);
		});
	}

	// Mirror the streaming scanner. A match may extend beyond the last permitted
	// start, and a short final suffix cannot contain another complete match.
	private static Integer continuation(SearchRequest request, List<Match> matches) {
		int cursor = matches.isEmpty() ? request.offset() : matches.getLast().offset() + request.query().length();
		if (matches.size() < request.maxMatches() && cursor < request.endExclusive()) {
			cursor = request.endExclusive();
			if (cursor > request.resultLength() - request.query().length() + 1) {
				return null;
			}
		}
		return cursor < request.resultLength() ? cursor : null;
	}

	private Page readFirst(List<Match> matches, Integer next) {
		if (matches.isEmpty()) {
			if (next == null) {
				return new Page(ToolResultText.error("No match"), Map.of(), -1);
			}
			String json = ToolResultText.JSON.writeValueAsString(Map.of("nextOffset", next));
			return new Page(json, Map.of(), -1);
		}
		Match first = matches.getFirst();
		var page = this.text.renderPage(first.content(), first.offset(), this.pageTokens);
		return new Page(page.json(), Map.of(), page.tokens());
	}

	private Page fit(List<Excerpt> matches, Integer next, Map<Integer, Long> positions, int queryLength,
			GrepContext context) {
		// A custom estimator may assign fewer tokens to a larger page.
		int candidateCount = this.text.usesJTokkit() ? initialMatchCount(matches) : matches.size();
		// Measure the serialized response, including escaped characters. Reduce the
		// number of matches first, then the excerpt of a single expensive match.
		while (true) {
			String json = candidateCount < matches.size()
					? render(matches.subList(0, candidateCount), matches.get(candidateCount).offset(), context)
					: render(matches, next, context);
			int tokens = this.text.count(json);
			if (tokens <= this.pageTokens) {
				if (candidateCount < matches.size()) {
					// Highly compressible text may still fit in a single page.
					candidateCount = matches.size();
					continue;
				}
				// Budgeting can move the excerpt start. Remember only the final
				// position so either offset can be read directly, also after UTF-8 text.
				for (Excerpt match : matches) {
					Integer start = match.contentOffset();
					if (start != null && start < match.offset() && !positions.isEmpty()) {
						long prefixBytes = ToolResultScanner.utf8Length(match.content(), 0, match.offset() - start);
						positions.put(start, positions.get(match.offset()) - prefixBytes);
					}
				}
				return new Page(json, Map.copyOf(positions), tokens);
			}
			if (candidateCount > 1) {
				// A prefix can overrepresent expensive early hits. Round up
				// its estimate and remeasure, always dropping at least one hit.
				long scaled = (long) candidateCount * this.pageTokens;
				candidateCount = candidateCount < matches.size()
						? Math.min(candidateCount - 1, (int) Math.ceilDiv(scaled, tokens))
						: Math.max(1, (int) (scaled / tokens));
				next = matches.get(candidateCount).offset();
				matches.subList(candidateCount, matches.size()).clear();
			}
			else if (!matches.isEmpty() && !matches.getFirst().content().isEmpty()) {
				matches.set(0, matches.getFirst().shorter(queryLength));
			}
			else {
				return new Page(ToolResultText.error("Token budget too small"), Map.of(), -1);
			}
		}
	}

	// As for read pages, four characters per token is only a sizing hint. Try
	// a prefix only if it can save at least half the matches. Include at least
	// two so a failed probe can reduce the match count before trimming context.
	private int initialMatchCount(List<Excerpt> matches) {
		int chars = 0;
		for (int i = 0; i < matches.size() / 2; i++) {
			chars += matches.get(i).content().length();
			if (i > 0 && chars >= 4L * this.pageTokens) {
				return i + 1;
			}
		}
		return matches.size();
	}

	private static String render(List<Excerpt> matches, Integer next, GrepContext context) {
		var fields = new LinkedHashMap<String, Object>();
		fields.put("matches", context.groupOverlaps(matches));
		if (next != null) {
			fields.put("nextOffset", next);
		}
		return ToolResultText.JSON.writeValueAsString(fields);
	}

	record Page(String json, Map<Integer, Long> positions, int tokens) {
	}

}
