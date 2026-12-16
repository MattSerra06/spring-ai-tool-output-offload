package io.github.mattserra06.ai.toolresult;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Builds a token-bounded grep response, resuming before the first omitted match. */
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
		while (matches.size() < MAX_MATCHES && scanner.find(query, end)) {
			positions.put(scanner.offset(), scanner.byteOffset());
			matches.add(new Match(scanner.offset(), scanner.peek(SNIPPET_LENGTH)));
			scanner.advance(query.length());
		}
		Integer next = scanner.hasMore() ? scanner.offset() : null;
		if (next != null) {
			positions.put(next, scanner.byteOffset());
		}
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

	private record Match(int offset, String content) {
	}

	record Page(String json, Map<Integer, Long> positions, int tokens) {
	}

}
