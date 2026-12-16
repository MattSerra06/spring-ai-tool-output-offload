package io.github.mattserra06.ai.toolresult;

import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.ai.tokenizer.JTokkitTokenCountEstimator;
import tools.jackson.databind.JsonNode;

import static org.assertj.core.api.Assertions.assertThat;

class ToolResultSearchTests {

	private static final ToolResultText TEXT = new ToolResultText(new JTokkitTokenCountEstimator());

	private final UUID ref = UUID.randomUUID();

	private final TrackingStore store = new TrackingStore();

	private final ReadToolResultCallback reader = new ReadToolResultCallback("scope", this.store, TEXT, 128);

	private final GrepToolResultCallback grep = new GrepToolResultCallback(this.reader);

	@Test
	void jumpsResumeFromTheNearestEarlierUnicodeBoundaryAcrossInterleavedResults() {
		int interval = ToolResultScanner.CHECKPOINT_INTERVAL;
		String prefix = "界".repeat(interval - 1) + "🚀";
		String first = prefix + "é".repeat(interval) + "needle";
		this.store.source = first;
		assertThat(this.grep.call(input(0, "needle", ""))).contains("needle");
		this.store.source = "x".repeat(first.length());
		String other = ToolResultText.JSON
			.writeValueAsString(Map.of("ref", UUID.randomUUID(), "offset", interval + 10));
		assertThat(parse(this.reader.call(other)).get("content").asString()).startsWith("xxx");
		assertThat(this.store.openedAt).isZero();

		this.store.source = first;
		int offset = interval + 10;
		var page = parse(this.reader.call(input(offset, "", "")));
		assertThat(this.store.openedAt).isEqualTo(prefix.getBytes(StandardCharsets.UTF_8).length);
		assertThat(page.get("content").asString()).startsWith("éé");
		assertThat(this.reader.call(input(interval, "", ""))).contains("Invalid offset");
		assertThat(this.reader.call(input(offset, "", ""))).isEqualTo(page.toString());
		assertThat(this.store.ranges).isOne();

		this.store.source = null;
		assertThat(this.reader.call(input(offset, "", ""))).contains("expired");
		assertThat(this.reader.call(input(offset + 1, "", ""))).contains("expired");
	}

	@Test
	void checkpointsAreBoundedAcrossReferencesAndSeparatedByScope() {
		var checkpoints = new ToolResultCheckpoints();
		var key = this.reader.key(this.ref);
		checkpoints.remember(key, 10, 20);
		assertThat(checkpoints.floor(ToolResultKey.of("other", this.ref), 10).offset()).isZero();
		for (int i = 0; i < ToolResultCheckpoints.CAPACITY; i++) {
			checkpoints.remember(this.reader.key(UUID.randomUUID()), 10, 20);
		}
		assertThat(checkpoints.floor(key, 10).offset()).isZero();
	}

	@Test
	void searchAndJumpResumeWithTwoBoundedReads() {
		String prefix = "日本é🚀".repeat(9000);
		this.store.source = prefix + "needle" + prefix;
		for (String query : new String[] { "needle", "" }) {
			int offset = query.isEmpty() ? prefix.length() - 3 : 0;
			int expected = query.isEmpty() ? offset : prefix.length();
			for (int i = 0; i < 3; i++) {
				var page = parse(this.reader.call(input(offset, i == 0 ? query : "", "")));
				assertThat(page.path("offset").asInt()).isEqualTo(expected);
				String content = page.path("content").asString();
				assertThat(this.store.source.substring(expected)).startsWith(content);
				expected += content.length();
				offset = page.get("nextOffset").asInt();
				assertThat(offset).isEqualTo(expected);
			}
		}
		assertThat(this.store.loads).isEqualTo(2);
		assertThat(this.store.ranges).isEqualTo(4);
	}

	@Test
	void grepPaginatesEscapedMatchesWithoutLossAndOpensEveryHitByByteRange() {
		String prefix = "a".repeat(16383);
		String unit = ".*🚀" + "\u0000".repeat(94);
		this.store.source = prefix + unit.repeat(25);
		int offset = 0;
		var hits = new ArrayList<Integer>();
		do {
			var page = parse(this.grep.call(input(offset, ".*🚀", "")));
			for (var match : page.get("matches")) {
				int hit = match.get("offset").asInt();
				hits.add(hit);
				var read = parse(this.reader.call(input(hit, "", "")));
				assertThat(read.get("content").asString()).startsWith(".*🚀");
			}
			int next = page.path("nextOffset").asInt(-1);
			assertThat(next == -1 || next > offset).isTrue();
			offset = next;
		}
		while (offset >= 0);
		assertThat(hits).hasSize(25);
		for (int i = 0; i < hits.size(); i++) {
			assertThat(hits.get(i)).isEqualTo(prefix.length() + i * unit.length());
		}
		assertThat(this.store.ranges).isEqualTo(25);
	}

	@Test
	void stopsBeforeTheNextCandidateEvenWhenItIsAlreadyBuffered() {
		for (int length : new int[] { 1, 32, 33, 1024 }) {
			String query = "x".repeat(length);
			this.store.source = "é🚀" + query + "tail";
			var limited = new ReadToolResultCallback("scope", this.store, TEXT, 128, 3);
			var search = new GrepToolResultCallback(limited);
			var first = parse(search.call(input(0, query, "")));
			assertThat(first.get("matches").size()).isZero();
			assertThat(first.get("nextOffset").asInt()).isEqualTo(3);
			var second = parse(search.call(input(3, query, "")));
			assertThat(second.at("/matches/0/offset").asInt()).isEqualTo(3);
		}
	}

	@Test
	void verifiesEveryMatchEvenWhenOnlyTheSuffixMatchesEarlier() throws IOException {
		// Both emoji share a low surrogate, so the final eight units are identical.
		for (int length : new int[] { 9, 32, 33, 1024 }) {
			String query = "a".repeat(length - 9) + "🚀1234567";
			String decoy = "é".repeat(length - 9) + "🪀1234567";
			String prefix = decoy + "界";
			String source = prefix + query + decoy + query;
			var scanner = new ToolResultScanner(new StringReader(source), 0, 0);
			var literal = new ToolResultScanner.Literal(query);
			for (int hit : new int[] { prefix.length(), source.length() - length }) {
				assertThat(scanner.find(literal, source.length())).isTrue();
				assertThat(scanner.offset()).isEqualTo(hit);
				assertThat(scanner.byteOffset())
					.isEqualTo(source.substring(0, hit).getBytes(StandardCharsets.UTF_8).length);
				scanner.advance(length);
			}
			assertThat(scanner.hasMore()).isFalse();
		}
	}

	@Test
	void doesNotFetchTheNextBlockForAnAlreadyBufferedMatch() throws IOException {
		String query = "a".repeat(31) + "b";
		var source = new StringReader(query) {
			@Override
			public int read(char[] buffer, int offset, int length) throws IOException {
				int count = super.read(buffer, offset, length);
				if (count < 0) {
					throw new AssertionError("Unexpected read past the match");
				}
				return count;
			}
		};
		var scanner = new ToolResultScanner(source, 0, 0);
		assertThat(scanner.find(query, query.length())).isTrue();
		assertThat(scanner.offset()).isZero();
	}

	@Test
	void matchesALongRepeatedPrefixAcrossBuffers() {
		String query = "a".repeat(1023) + "b";
		this.store.source = "a".repeat(1048576) + "b";
		var page = parse(this.grep.call(input(0, query, "")));
		assertThat(page.at("/matches/0/offset").asInt()).isEqualTo(1048576 - 1023);
		assertThat(page.has("nextOffset")).isFalse();
	}

	@Test
	void continuesEmptyPagesAndMatchesAcrossScanBoundary() {
		this.store.source = "ab🚀cdneedle";
		var limited = new ReadToolResultCallback("scope", this.store, TEXT, 128, 3);
		var search = new GrepToolResultCallback(limited);
		var first = parse(search.call(input(0, "needle", "")));
		assertThat(first.get("matches").size()).isZero();
		assertThat(first.get("nextOffset").asInt()).isEqualTo(4);
		var second = parse(search.call(input(4, "needle", "")));
		assertThat(second.at("/matches/0/offset").asInt()).isEqualTo(6);
		assertThat(second.has("nextOffset")).isFalse();
		assertThat(parse(limited.call(input(0, "needle", ""))).get("nextOffset").asInt()).isEqualTo(4);
		assertThat(parse(limited.call(input(4, "needle", ""))).get("content").asString()).isEqualTo("needle");
	}

	@Test
	void rejectsMalformedUnicodeOffsetsAndInvalidQueries() {
		this.store.source = "🚀";
		assertThat(this.reader.call(input(1, "", ""))).contains("Invalid offset");
		assertThat(this.reader.call(input(3, "", ""))).contains("Invalid offset");
		assertThat(this.grep.call(input(0, "", ""))).contains("literal query");
		assertThat(this.grep.call(input(0, "a".repeat(1025), ""))).contains("literal query");
		for (String half : new String[] { "🚀".substring(0, 1), "🚀".substring(1) }) {
			assertThat(this.reader.call(input(0, half, ""))).contains("literal query");
		}
		this.store.source = "{\"key\":\"\\ud800\"}";
		assertThat(this.grep.call(input(2, "x", "/key"))).contains("error");
	}

	@Test
	void selectedOffsetsNeverContaminateTheRawCursorOrBypassExpiry() {
		this.store.source = "{\"data\":\"界abcabc\"}";
		var selected = parse(this.grep.call(input(0, "abc", "/data")));
		assertThat(selected.at("/matches/1/offset").asInt()).isEqualTo(4);
		assertThat(parse(this.reader.call(input(4, "", ""))).get("content").asString())
			.isEqualTo(this.store.source.substring(4));
		assertThat(this.reader.call(input(0, "", "/missing"))).contains("not found");
		var raw = parse(this.grep.call(input(0, "abc", "")));
		this.store.source = null;
		assertThat(this.reader.call(input(raw.at("/matches/0/offset").asInt(), "", ""))).contains("expired");
		assertThat(this.grep.call(input(0, "abc", ""))).contains("expired");
	}

	private JsonNode parse(String json) {
		assertThat(TEXT.count(json)).isLessThanOrEqualTo(128);
		assertThat(json).doesNotContain("\"error\"");
		return ToolResultText.JSON.readTree(json);
	}

	private String input(int offset, String query, String pointer) {
		return ToolResultText.JSON
			.writeValueAsString(Map.of("ref", this.ref, "offset", offset, "query", query, "pointer", pointer));
	}

	private static class TrackingStore implements ToolResultStore {

		private String source;

		private int loads;

		private int ranges;

		private long openedAt;

		@Override
		public Optional<InputStream> openStream(ToolResultKey key, long byteOffset) {
			this.openedAt = byteOffset;
			return ToolResultStore.super.openStream(key, byteOffset);
		}

		@Override
		public Optional<String> find(ToolResultKey key) {
			this.loads++;
			return Optional.ofNullable(this.source);
		}

		@Override
		public Optional<byte[]> read(ToolResultKey key, long offset, int length) {
			this.ranges++;
			assertThat(length).isLessThan(1600);
			return Optional.ofNullable(this.source).map(value -> {
				byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
				return Arrays.copyOfRange(bytes, (int) offset, Math.min(bytes.length, (int) offset + length));
			});
		}

		@Override
		public void save(ToolResultKey key, String content, Instant expiry) {
			throw new AssertionError();
		}

		@Override
		public void deleteExpired() {
			throw new AssertionError();
		}

	}

}
