package io.github.mattserra06.ai.toolresult;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import io.github.mattserra06.ai.toolresult.SearchableToolResultStore.Match;
import io.github.mattserra06.ai.toolresult.SearchableToolResultStore.SearchRequest;

/**
 * Renders literal matches from a stream or a searchable store. Both paths apply the same
 * token budget and resume before the first omitted grep match. A read with a query
 * returns a page starting at the first match.
 */
final class ToolResultSearch {

	private static final int MAX_MATCHES = 20;

	private static final int SNIPPET_LENGTH = 96;

	private final ToolResultText text;

	private final int pageTokens;

	private final int maxScanChars;

	ToolResultSearch(ToolResultText text, int pageTokens, int maxScanChars) {
		this.text = text;
		this.pageTokens = pageTokens;
		this.maxScanChars = maxScanChars;
	}

	Page search(ToolResultScanner scanner, String query) throws IOException {
		int end = scanner.endAfter(this.maxScanChars);
		var matches = new ArrayList<Match>();
		var positions = new LinkedHashMap<Integer, Long>();
		var literal = new ToolResultScanner.Literal(query);
		while (matches.size() < MAX_MATCHES && scanner.find(literal, end)) {
			positions.put(scanner.offset(), scanner.byteOffset());
			matches.add(new Match(scanner.offset(), scanner.peek(SNIPPET_LENGTH)));
			scanner.advance(query.length());
		}
		Integer next = scanner.hasMore() ? scanner.offset() : null;
		if (next != null) {
			positions.put(next, scanner.byteOffset());
		}
		return fit(matches, next, positions);
	}

	Optional<Page> search(SearchableToolResultStore store, ToolResultKey key, String query, int offset, int length,
			boolean grep) {
		int excerpt = grep ? SNIPPET_LENGTH : (int) Math.min(Integer.MAX_VALUE, 4L * this.pageTokens + 2);
		var request = new SearchRequest(query, offset, length, this.maxScanChars, grep ? MAX_MATCHES : 1, excerpt);
		return store.search(key, request).map(matches -> {
			Integer next = continuation(request, matches);
			if (!grep) {
				return readFirst(matches, next);
			}
			var positions = new LinkedHashMap<Integer, Long>();
			for (Match match : matches) {
				positions.put(match.offset(), (long) match.offset());
			}
			if (next != null) {
				positions.put(next, next.longValue());
			}
			return fit(new ArrayList<>(matches), next, positions);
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
			return new Page(json, Map.of(next, next.longValue()), -1);
		}
		Match first = matches.getFirst();
		var page = this.text.renderPage(first.content(), first.offset(), this.pageTokens);
		int after = first.offset() + page.consumed();
		return new Page(page.json(), Map.of(after, (long) after), page.tokens());
	}

	private Page fit(List<Match> matches, Integer next, Map<Integer, Long> positions) {
		// Measure the serialized response, including escaped characters. Reduce the
		// number of matches first, then the excerpt of a single expensive match.
		while (true) {
			String json = render(matches, next);
			int tokens = this.text.count(json);
			if (tokens <= this.pageTokens) {
				return new Page(json, Map.copyOf(positions), tokens);
			}
			if (matches.size() > 1) {
				int keep = Math.max(1, (int) ((long) matches.size() * this.pageTokens / tokens));
				next = matches.get(keep).offset();
				matches.subList(keep, matches.size()).clear();
			}
			else if (!matches.isEmpty() && !matches.getFirst().content().isEmpty()) {
				Match match = matches.getFirst();
				int length = match.content().length() / 2;
				if (length > 0 && Character.isHighSurrogate(match.content().charAt(length - 1))) {
					length--;
				}
				matches.set(0, new Match(match.offset(), match.content().substring(0, length)));
			}
			else {
				return new Page(ToolResultText.error("Token budget too small"), Map.of(), -1);
			}
		}
	}

	private static String render(List<Match> matches, Integer next) {
		var fields = new LinkedHashMap<String, Object>();
		fields.put("matches", matches);
		if (next != null) {
			fields.put("nextOffset", next);
		}
		return ToolResultText.JSON.writeValueAsString(fields);
	}

	record Page(String json, Map<Integer, Long> positions, int tokens) {
	}

}
