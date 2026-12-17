package io.github.mattserra06.ai.toolresult;

import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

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

	@Test
	void acceptsOnlyBoundedIntegerLineCountsBeforeOpeningTheStore() {
		for (String value : new String[] { "-1", "6", "1.5", "2147483648", "true", "\"1\"" }) {
			for (String field : new String[] { "before", "after" }) {
				String request = """
						{"ref":"%s","query":"needle","%s":%s}
						""".formatted(this.ref, field, value);
				assertThat(this.grep.call(request)).contains("integers from 0 to 5");
			}
		}
		assertThat(this.store.loads).isZero();
	}

	@Test
	void keepsPlainGrepUnchangedWhenLineCountsAreNullOrZero() {
		this.store.source = "prefix needle" + "x".repeat(150);
		String plain = this.grep.call(input(0, "needle", ""));
		assertThat(plain).isEqualTo(context(0, 0, 0));
		assertThat(plain).isEqualTo(this.grep.call("""
				{"ref":"%s","query":"needle","before":null,"after":null}
				""".formatted(this.ref)));
		var hit = parse(plain).at("/matches/0");
		assertThat(hit.has("contentOffset")).isFalse();
		assertThat(hit.get("content").asString()).isEqualTo("needle" + "x".repeat(90));
	}

	@Test
	void exposesOptionalGroupingOnlyOnGrep() {
		var grepSchema = ToolResultText.JSON.readTree(this.grep.getToolDefinition().inputSchema());
		var readSchema = ToolResultText.JSON.readTree(this.reader.getToolDefinition().inputSchema());
		assertThat(grepSchema.at("/properties/group/type").asString()).isEqualTo("boolean");
		assertThat(grepSchema.get("required")).isEqualTo(ToolResultText.JSON.valueToTree(List.of("ref", "query")));
		assertThat(readSchema.get("properties").has("group")).isFalse();
	}

	@Test
	void groupsOnlyOverlappingLineContextWhenRequested() {
		String lines = "é🚀\r\nneedle a\r\nshared\r\nneedle b\r\nend";
		this.store.source = lines + "\r\nother\r\nneedle c";
		String plain = context(0, 1, 1);
		assertThat(parse(plain).get("matches").size()).isEqualTo(3);
		for (String value : new String[] { "false", "null" }) {
			assertThat(grouped(1, value)).isEqualTo(plain);
		}
		var matches = parse(grouped(1, "true")).get("matches");
		assertThat(matches.size()).isEqualTo(2);
		var group = matches.get(0);
		assertThat(group.get("content").asString()).isEqualTo(lines);
		assertThat(group.get("contentOffset").asInt()).isZero();
		assertThat(group.at("/offsets/0").asInt()).isEqualTo(lines.indexOf("needle"));
		assertThat(group.at("/offsets/1").asInt()).isEqualTo(lines.lastIndexOf("needle"));
		assertThat(matches.get(1)).isEqualTo(parse(plain).at("/matches/2"));
		for (var offset : group.get("offsets")) {
			var excerpt = parse(this.reader.call(input(offset.asInt(), "", "")));
			assertThat(excerpt.get("content").asString()).startsWith("needle");
		}
		assertThat(this.store.ranges).isEqualTo(2);
	}

	@Test
	void validatesGroupingBeforeOpeningTheStoreAndIgnoresItWithoutContext() {
		assertThat(grouped(1, "\"true\"")).contains("boolean");
		assertThat(this.store.loads).isZero();
		this.store.source = "needle needle";
		assertThat(grouped(0, "true")).isEqualTo(context(0, 0, 0));
	}

	@Test
	void mergesEarlierExcerptsWhenOnlyTheLastWindowContainsARealLineBreak() {
		String line = "needle\\na\\nb\\nc\\nneedle\\nd\\ne\\nf\\nneedle" + "x".repeat(500);
		this.store.source = line + "\n";
		var matches = parse(grouped(1, "true")).get("matches");
		assertThat(matches.size()).isOne();
		assertThat(matches.at("/0/content").asString()).isEqualTo(this.store.source);
		assertThat(matches.at("/0/offsets").size()).isEqualTo(3);
	}

	@Test
	void resumesAtTheFirstOmittedHitEvenWhenASingleLiteralExceedsThePage() {
		for (String query : new String[] { "needle", "🚀".repeat(100) }) {
			String unit = "é🚀 " + query + " detail\n";
			String log = unit.repeat(43);
			this.store.source = ToolResultText.JSON.writeValueAsString(Map.of("log", log));
			int offset = 0;
			int hits = 0;
			boolean grouped = false;
			do {
				String request = ToolResultText.JSON.writeValueAsString(Map.of("ref", this.ref, "offset", offset,
						"pointer", "/log", "query", query, "before", 1, "after", 1, "group", true));
				var page = parse(this.grep.call(request));
				for (var match : page.get("matches")) {
					int start = match.get("contentOffset").asInt();
					assertThat(log.substring(start)).startsWith(match.get("content").asString());
					grouped |= match.has("offsets");
					var offsets = match.has("offsets") ? match.get("offsets").values() : List.of(match.get("offset"));
					for (var hit : offsets) {
						assertThat(hit.asInt()).isEqualTo(hits++ * unit.length() + unit.indexOf(query));
					}
				}
				int next = page.path("nextOffset").asInt(-1);
				assertThat(next == -1 || next > offset).isTrue();
				offset = next;
			}
			while (offset >= 0);
			assertThat(hits).isEqualTo(43);
			assertThat(grouped).isEqualTo(query.equals("needle"));
		}
	}

	@Test
	void includesTheMatchingLineAndPreservesTheLiteralOffsetAcrossRefills() {
		String prefix = "x".repeat(16378) + "\r\n";
		String lines = "é🚀\r\nsee needle here\r\ndétails";
		this.store.source = prefix + lines + "\r\nignored";
		int offset = this.store.source.indexOf("needle");
		// Prime an exact match checkpoint. Context still needs the earlier text.
		parse(this.grep.call(input(0, "needle", "")));
		var hit = parse(context(offset, 1, 1)).at("/matches/0");
		assertThat(hit.get("offset").asInt()).isEqualTo(offset);
		assertThat(hit.get("contentOffset").asInt()).isEqualTo(prefix.length());
		assertThat(hit.get("content").asString()).isEqualTo(lines);
		int loads = this.store.loads;
		var excerpt = parse(this.reader.call(input(prefix.length(), "", "")));
		assertThat(excerpt.get("content").asString()).startsWith(lines);
		assertThat(this.store.loads).isEqualTo(loads);
		assertThat(this.store.ranges).isOne();
		assertThat(parse(this.reader.call(input(offset, "", ""))).get("content").asString()).startsWith("needle");
		assertThat(parse(context(offset, 0, 1)).at("/matches/0/content").asString())
			.isEqualTo("see needle here\r\ndétails");
		assertThat(parse(context(offset, 1, 0)).at("/matches/0/content").asString())
			.isEqualTo("é🚀\r\nsee needle here");
	}

	@Test
	void preservesEscapesInSerializedStringsAndUsesDecodedOffsetsForJsonPointers() {
		String log = "unrelated\npath\\name\nneedle\ntrace\nend";
		this.store.source = ToolResultText.JSON.writeValueAsString(log);
		var raw = parse(context(0, 1, 1)).at("/matches/0");
		assertThat(raw.get("content").asString()).isEqualTo("path\\\\name\\nneedle\\ntrace");
		assertThat(raw.get("offset").asInt()).isEqualTo(this.store.source.indexOf("needle"));
		this.store.source = ToolResultText.JSON.writeValueAsString(Map.of("log", log));
		String request = ToolResultText.JSON
			.writeValueAsString(Map.of("ref", this.ref, "query", "needle", "pointer", "/log", "before", 1, "after", 1));
		var selected = parse(this.grep.call(request)).at("/matches/0");
		assertThat(selected.get("content").asString()).isEqualTo("path\\name\nneedle\ntrace");
		assertThat(selected.get("contentOffset").asInt()).isEqualTo(log.indexOf("path"));
		assertThat(selected.get("offset").asInt()).isEqualTo(log.indexOf("needle"));
	}

	@Test
	void recognizesEscapedCrLfWithoutDroppingALiteralBackslash() {
		this.store.source = ToolResultText.JSON.writeValueAsString("start\r\nneedle\r\nnext\r\nlast");
		assertThat(parse(context(0, 0, 1)).at("/matches/0/content").asString()).isEqualTo("needle\\r\\nnext");
		this.store.source = ToolResultText.JSON.writeValueAsString("start\nneedle\npath\\r\nlast");
		assertThat(parse(context(0, 0, 1)).at("/matches/0/content").asString()).isEqualTo("needle\\npath\\\\r");
	}

	@Test
	void keepsLiteralBackslashesInDecodedJsonText() {
		String path = "C:\\new\\name needle";
		this.store.source = ToolResultText.JSON
			.writeValueAsString(Map.of("data", Map.of("path", path), "other", "private"));
		String request = ToolResultText.JSON
			.writeValueAsString(Map.of("ref", this.ref, "query", "needle", "pointer", "/data/path", "after", 1));
		var hit = parse(this.grep.call(request)).at("/matches/0");
		assertThat(hit.get("content").asString()).isEqualTo(path);
		assertThat(hit.get("contentOffset").asInt()).isZero();
	}

	@Test
	void removesExpensiveContextBeforeSplittingALiteralThatFits() {
		String query = "界".repeat(100);
		this.store.source = "🚀".repeat(256) + "\n" + query + "\n" + "🚀".repeat(256);
		String request = ToolResultText.JSON
			.writeValueAsString(Map.of("ref", this.ref, "query", query, "before", 1, "after", 1));
		var hit = parse(this.grep.call(request)).at("/matches/0");
		assertThat(hit.get("content").asString()).isEqualTo(query);
		assertThat(hit.get("contentOffset").asInt()).isEqualTo(513);
		assertThat(parse(this.reader.call(input(513, "", ""))).get("content").asString()).startsWith("界");
	}

	@Test
	void keepsLookaheadOutsideTheScanBudgetAndResumesWithEarlierLines() {
		this.store.source = "one\ntwo\nneedle\nthree\nfour";
		var limited = new GrepToolResultCallback(new ReadToolResultCallback("scope", this.store, TEXT, 128, 8));
		var first = parse(limited.call(contextInput(0, 1, 1)));
		assertThat(first.get("matches").size()).isZero();
		assertThat(first.get("nextOffset").asInt()).isEqualTo(8);
		var next = parse(limited.call(contextInput(8, 1, 1)));
		assertThat(next.at("/matches/0/content").asString()).isEqualTo("two\nneedle\nthree");
		assertThat(next.at("/matches/0/offset").asInt()).isEqualTo(8);
		assertThat(next.get("nextOffset").asInt()).isEqualTo(16);
	}

	@Test
	void keepsEveryHitWhenDenseAndSparseExcerptsShareAPage() throws IOException {
		var input = new StringBuilder();
		for (int i = 0; i < 20; i++) {
			input.append("hit").append(i >= 2 && i <= 5 ? "界".repeat(50) + " ".repeat(43) : " ".repeat(93));
		}
		var search = new ToolResultSearch(TEXT, 128, input.length());
		int offset = 0;
		int hits = 0;
		int pages = 0;
		while (true) {
			var scanner = new ToolResultScanner(new StringReader(input.substring(offset)), offset, 0);
			var page = search.search(scanner, "hit", GrepContext.NONE);
			var result = parse(page.json());
			pages++;
			for (var hit : result.get("matches")) {
				assertThat(hit.get("offset").asInt()).isEqualTo(hits++ * 96);
			}
			if (!result.has("nextOffset")) {
				break;
			}
			int next = result.get("nextOffset").asInt();
			assertThat(next).isGreaterThan(offset).isEqualTo(hits * 96);
			offset = next;
		}
		assertThat(hits).isEqualTo(20);
		assertThat(pages).isLessThanOrEqualTo(4);
	}

	@Test
	void triesAllMatchesWhenALargePrefixCompressesWell() throws IOException {
		String source = ("hit" + " ".repeat(600)).repeat(19);
		var scanner = new ToolResultScanner(new StringReader(source), 0, 0);
		var context = new GrepContext(1, 1, false, false);
		scanner.retainPrefix(context.prefixLength());
		var page = new ToolResultSearch(TEXT, 1024, source.length()).search(scanner, "hit", context);
		var json = ToolResultText.JSON.readTree(page.json());
		assertThat(json.get("matches").size()).isEqualTo(19);
		assertThat(json.has("nextOffset")).isFalse();
		assertThat(TEXT.count(page.json())).isEqualTo(page.tokens()).isLessThanOrEqualTo(1024);
	}

	@Test
	void givesNonMonotonicEstimatorsTheEntirePage() throws IOException {
		var sizes = new ArrayList<Integer>();
		var text = new ToolResultText(new JTokkitTokenCountEstimator() {
			@Override
			public int estimate(String json) {
				int size = ToolResultText.JSON.readTree(json).get("matches").size();
				sizes.add(size);
				return size == 20 ? 10 : 200;
			}
		});
		String source = ("hit" + "x".repeat(100)).repeat(20);
		var scanner = new ToolResultScanner(new StringReader(source), 0, 0);
		var page = new ToolResultSearch(text, 128, source.length()).search(scanner, "hit", GrepContext.NONE);
		assertThat(sizes).containsExactly(20);
		assertThat(page.tokens()).isEqualTo(10);
	}

	@Test
	void shrinksContextAroundTheMatchAndPaginatesWithoutSkippingHits() {
		String block = "🚀".repeat(300) + "needle" + "界".repeat(300) + "\n";
		this.store.source = block.repeat(23);
		int offset = 0;
		int count = 0;
		do {
			var page = parse(context(offset, 5, 5));
			for (var hit : page.get("matches")) {
				int expected = block.length() * count++ + 600;
				assertThat(hit.get("offset").asInt()).isEqualTo(expected);
				int start = hit.get("contentOffset").asInt();
				String content = hit.get("content").asString();
				assertThat(content).contains("needle");
				assertThat(this.store.source.substring(start)).startsWith(content);
				assertThat(StandardCharsets.UTF_8.newEncoder().canEncode(content)).isTrue();
			}
			int next = page.path("nextOffset").asInt(-1);
			assertThat(next == -1 || next > offset).isTrue();
			offset = next;
		}
		while (offset >= 0);
		assertThat(count).isEqualTo(23);
	}

	private String grouped(int lines, String group) {
		return this.grep.call("""
				{"ref":"%s","query":"needle","before":%d,"after":%d,"group":%s}
				""".formatted(this.ref, lines, lines, group));
	}

	private String context(int offset, int before, int after) {
		return this.grep.call(contextInput(offset, before, after));
	}

	private String contextInput(int offset, int before, int after) {
		return ToolResultText.JSON.writeValueAsString(
				Map.of("ref", this.ref, "offset", offset, "query", "needle", "before", before, "after", after));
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

	@Test
	void aBlockedSearchDoesNotSerializeOtherSearchesOnTheSameReader() throws Exception {
		var first = new AtomicBoolean(true);
		var entered = new CountDownLatch(1);
		var release = new CountDownLatch(1);
		var shared = new TrackingStore() {
			@Override
			public Optional<String> find(ToolResultKey key) {
				if (first.getAndSet(false)) {
					entered.countDown();
					try {
						assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
					}
					catch (InterruptedException ex) {
						Thread.currentThread().interrupt();
						throw new AssertionError(ex);
					}
				}
				return Optional.of("line\nneedle\nnext");
			}
		};
		var search = new GrepToolResultCallback(new ReadToolResultCallback("scope", shared, TEXT, 128));
		String request = contextInput(0, 1, 1);
		try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
			var blocked = workers.submit(() -> search.call(request));
			try {
				assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
				var parallel = workers.submit(() -> search.call(request));
				assertThat(parallel.get(5, TimeUnit.SECONDS)).contains("needle", "next");
			}
			finally {
				release.countDown();
			}
			assertThat(blocked.get(5, TimeUnit.SECONDS)).contains("needle", "next");
		}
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
