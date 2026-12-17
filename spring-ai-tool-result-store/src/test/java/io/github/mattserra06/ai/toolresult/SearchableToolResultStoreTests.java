package io.github.mattserra06.ai.toolresult;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolExecutionResult;
import org.springframework.ai.tokenizer.JTokkitTokenCountEstimator;

import static org.assertj.core.api.Assertions.assertThat;

class SearchableToolResultStoreTests {

	private final TestStore store = new TestStore();

	private final ToolResultProcessor processor = new ToolResultProcessor(this.store, new JTokkitTokenCountEstimator(),
			new ToolResultLimits(256, 512, 128, 128, Duration.ofMinutes(5), 128));

	private final ReadToolResultCallback reader = this.processor.reader("scope");

	@Test
	void storeAndScannerReturnIdenticalPagesAtScanAndTokenBoundaries() {
		String content = "x".repeat(127) + "needle" + "x".repeat(140) + "needle\n".repeat(120);
		String ref = store(content);
		// The same scope in a later request has no length hint and uses the scanner.
		var later = this.processor.reader("scope");
		for (boolean grep : new boolean[] { true, false }) {
			for (String query : List.of("needle", "x", "missing", "\\")) {
				for (int offset : new int[] { 0, 1, 128, 129, 260, content.length() - 3, content.length() }) {
					String input = ToolResultText.JSON
						.writeValueAsString(Map.of("ref", ref, "offset", offset, "query", query));
					int searches = this.store.searches;
					assertThat(this.reader.retrieve(input, grep)).as("grep=%s query=%s offset=%s", grep, query, offset)
						.isEqualTo(later.retrieve(input, grep));
					assertThat(this.store.searches).isEqualTo(searches + 1);
				}
			}
		}
	}

	@Test
	void groupsOverlappingContextIdenticallyInTheStoreAndScanner() {
		this.store.context = true;
		String ref = store("start\n" + "needle item\n".repeat(150));
		var scanner = this.processor.reader("scope");
		int offset = 0;
		for (int i = 0; i < 3; i++) {
			String input = ToolResultText.JSON.writeValueAsString(
					Map.of("ref", ref, "query", "needle", "offset", offset, "before", 1, "after", 1, "group", true));
			String page = this.reader.retrieve(input, true);
			assertThat(page).isEqualTo(scanner.retrieve(input, true));
			var result = ToolResultText.JSON.readTree(page);
			assertThat(result.at("/matches/0/offsets").size()).isGreaterThan(1);
			offset = result.get("nextOffset").asInt();
		}
		assertThat(this.store.searches).isEqualTo(3);
	}

	@Test
	void respectsFallbackSelectionAndExpiryEvenAfterAnAcceleratedHit() {
		String ref = store("{\"value\":\"" + "abc ".repeat(600) + "needle\"}");
		String input = ToolResultText.JSON.writeValueAsString(Map.of("ref", ref, "query", "needle", "offset", 2400));
		String hit = this.reader.retrieve(input, true);
		assertThat(hit).contains("needle");
		this.store.fallback = true;
		assertThat(this.reader.retrieve(input, true)).isEqualTo(hit);
		assertThat(this.store.searches).isEqualTo(2);
		String selection = ToolResultText.JSON
			.writeValueAsString(Map.of("ref", ref, "query", "abc", "pointer", "/value"));
		assertThat(this.reader.call(selection)).contains("\"offset\":0");
		assertThat(this.store.searches).isEqualTo(2);
		this.store.content = null;
		assertThat(this.reader.retrieve(input, true)).contains("Unknown or expired");
	}

	@Test
	void skipsSingleByteSearchForMultibytePrefixesButStillChecksExpiry() {
		String ref = store("é😀needle " + "x ".repeat(512));
		String request = ToolResultText.JSON.writeValueAsString(Map.of("ref", ref, "query", "needle"));
		assertThat(this.reader.call(request)).contains("\"offset\":3");
		assertThat(this.reader.retrieve(request, true)).contains("\"offset\":3");
		this.store.content = null;
		assertThat(this.reader.call(request)).contains("Unknown or expired");
		assertThat(this.store.searches).isZero();
	}

	@Test
	void anAsciiPrefixStillNeedsStoreVerification() {
		String ref = store("x ".repeat(512) + "é😀needle");
		this.store.fallback = true;
		String request = ToolResultText.JSON
			.writeValueAsString(Map.of("ref", ref, "offset", 1027, "query", "needle"));
		assertThat(this.reader.call(request)).contains("\"offset\":1027");
		assertThat(this.store.searches).isOne();
	}

	@Test
	void streamsWhenAStoreDoesNotImplementContextSearch() {
		String ref = store("start\nprefix\nneedle\nsuffix\n" + "x ".repeat(512));
		String request = ToolResultText.JSON
			.writeValueAsString(Map.of("ref", ref, "query", "needle", "before", 1, "after", 1));
		String page = this.reader.retrieve(request, true);
		assertThat(ToolResultText.JSON.readTree(page).at("/matches/0/content").asString())
			.isEqualTo("prefix\nneedle\nsuffix");
		assertThat(this.store.searches).isZero();
		this.store.content = null;
		assertThat(this.reader.retrieve(request, true)).contains("expired");
	}

	@Test
	void evictsOldLengthHintsAcrossResults() {
		var hints = new ToolResultCheckpoints();
		var first = this.reader.key(UUID.randomUUID());
		hints.rememberLength(first, 123);
		assertThat(hints.length(first)).isEqualTo(123);
		for (int i = 0; i < ToolResultCheckpoints.CAPACITY; i++) {
			hints.rememberLength(this.reader.key(UUID.randomUUID()), i);
		}
		assertThat(hints.length(first)).isNegative();
	}

	private String store(String content) {
		var part = new ToolResultPart("1", "source", List.of(TextPart.of(content)), false, null, Map.of());
		var response = ToolResponseMessage.builder().result(part).build();
		var prompt = new Prompt("test", ToolCallingChatOptions.builder().toolCallbacks(this.reader).build());
		var batch = ToolExecutionResult.builder().conversationHistory(List.of(response)).returnDirect(false).build();
		var messages = this.processor.process(prompt, batch).conversationHistory();
		var preview = ((ToolResponseMessage) messages.getLast()).getResponses().getFirst().responseData();
		return ToolResultText.JSON.readTree(preview).get("ref").asString();
	}

	private static final class TestStore implements SearchableToolResultStore {

		private ToolResultKey key;

		private String content;

		private int searches;

		private boolean fallback;

		private boolean context;

		@Override
		public void save(ToolResultKey key, String content, Instant expiry) {
			this.key = key;
			this.content = content;
		}

		@Override
		public Optional<String> find(ToolResultKey key) {
			return this.key.equals(key) ? Optional.ofNullable(this.content) : Optional.empty();
		}

		@Override
		public Optional<List<Match>> search(ToolResultKey key, SearchRequest request) {
			return search(key, request, 0);
		}

		@Override
		public Optional<List<Match>> searchWithContext(ToolResultKey key, SearchRequest request, int precedingChars) {
			return this.context ? search(key, request, precedingChars)
					: SearchableToolResultStore.super.searchWithContext(key, request, precedingChars);
		}

		private Optional<List<Match>> search(ToolResultKey key, SearchRequest request, int prefix) {
			this.searches++;
			if (this.fallback || find(key).isEmpty()) {
				return Optional.empty();
			}
			assertThat(request.resultLength()).isEqualTo(this.content.length());
			List<Match> matches = new ArrayList<>();
			int pos = this.content.indexOf(request.query(), request.offset());
			while (pos >= 0 && pos < request.endExclusive() && matches.size() < request.maxMatches()) {
				int end = Math.min(this.content.length(), pos + request.excerptLength());
				matches.add(new Match(pos, this.content.substring(Math.max(0, pos - prefix), end)));
				pos = this.content.indexOf(request.query(), pos + request.query().length());
			}
			return Optional.of(matches);
		}

		@Override
		public void deleteExpired() {
		}

	}

}
