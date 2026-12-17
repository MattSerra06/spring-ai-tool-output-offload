package io.github.mattserra06.ai.toolresult;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Arrays;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.tokenizer.JTokkitTokenCountEstimator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ReadToolResultCallbackTests {

	private static final ToolResultText TEXT = new ToolResultText(new JTokkitTokenCountEstimator());

	private final UUID reference = UUID.randomUUID();

	@TempDir
	Path directory;

	@Test
	void reusesOnlyTheUnchangedPageFromTheSameEstimator() {
		var calls = new AtomicInteger();
		var counter = new ToolResultText(new JTokkitTokenCountEstimator() {
			@Override
			public int estimate(String value) {
				calls.incrementAndGet();
				return value.length();
			}
		});
		var store = new FileSystemToolResultStore(this.directory);
		var reader = new ReadToolResultCallback("scope", store, counter, 128);
		store.save(reader.key(this.reference), "hello", Instant.now().plusSeconds(120));

		var page = reader.call(input(0, ""));
		assertThat(reader.estimatePage(page, counter).tokens()).isEqualTo(page.length());
		assertThat(calls.get()).isOne();
		assertThat(reader.estimatePage(page, TEXT).tokens()).isEqualTo(TEXT.count(page));

		var grep = new GrepToolResultCallback(reader);
		String matches = grep
			.call(ToolResultText.JSON.writeValueAsString(Map.of("ref", this.reference, "query", "hello")));
		assertThat(reader.estimatePage(matches, counter).tokens()).isEqualTo(matches.length());
		assertThat(calls.get()).isEqualTo(2);
		// A parallel read can have replaced the hint. A manager can also rewrite JSON.
		assertThat(reader.estimatePage(page, counter).tokens()).isEqualTo(page.length());
		assertThat(reader.estimatePage(matches + " ", counter).tokens()).isEqualTo(matches.length() + 1);
		assertThat(calls.get()).isEqualTo(4);
	}

	@Test
	void boundsArgumentsBeforeParsingForBothTools() {
		var reader = reader("hello");
		var grep = new GrepToolResultCallback(reader);
		String args = ToolResultText.JSON.writeValueAsString(Map.of("ref", this.reference, "query", "hello"));
		String atLimit = args + " ".repeat(65536 - args.length());
		assertThat(reader.call(atLimit)).contains("hello");
		assertThat(grep.call(atLimit)).contains("hello");
		String error = ToolResultText.error("Tool arguments exceed 65536 UTF-16 units");
		assertThat(reader.call(atLimit + " ")).isEqualTo(error);
		assertThat(grep.call(atLimit + "{")).isEqualTo(error);
	}

	@Test
	void reportsStorageFailureDuringJsonSelectionForBothTools() throws IOException {
		var store = mock(ToolResultStore.class);
		var reader = new ReadToolResultCallback("scope", store, TEXT, 128);
		var stream = InputStream.nullInputStream();
		stream.close();
		when(store.openStream(reader.key(this.reference), 0)).thenReturn(Optional.of(stream));
		String args = ToolResultText.JSON
			.writeValueAsString(Map.of("ref", this.reference, "pointer", "/value", "query", "hello"));
		String error = ToolResultText.error("Tool result storage unavailable");
		assertThat(reader.call(args)).isEqualTo(error);
		assertThat(new GrepToolResultCallback(reader).call(args)).isEqualTo(error);
	}

	@Test
	void acceptsOnlyUtf8JsonAndChecksTheSuffixAfterAPointerMatch() {
		String json = "{\"value\":\"日本🚀\"}";
		assertThat(reader(json).call(input(0, "/value"))).contains("日本🚀");
		assertThat(reader(json + " invalid").call(input(0, "/value"))).contains("Invalid JSON");
		// UTF-16LE ASCII also happens to be valid UTF-8 containing NULs. Jackson must
		// not auto-detect a different encoding for this invalid JSON document.
		String padded = new String("{\"value\":1}".getBytes(StandardCharsets.UTF_16LE), StandardCharsets.UTF_8);
		assertThat(reader(padded).call(input(0, "/value"))).contains("Invalid JSON");
	}

	@Test
	void reopensTheSelectedValueAtItsUtf8PositionAndChecksExpiry() {
		var store = mock(ToolResultStore.class);
		var reader = new ReadToolResultCallback("scope", store, TEXT, 128);
		var key = reader.key(this.reference);
		String prefix = "{\"🚀\":\"" + "界".repeat(3000) + "\",\"a/b\":[0, ";
		String suffix = "\"🚀\\nhello\"],\"a/b\":[1,\"other\"]}";
		when(store.openStream(key, 0)).thenReturn(stream(prefix + suffix));
		long position = prefix.getBytes(StandardCharsets.UTF_8).length;
		when(store.openStream(key, position)).thenReturn(stream(suffix)).thenReturn(Optional.empty());

		String pointer = "/a~1b/1";
		String args = ToolResultText.JSON
			.writeValueAsString(Map.of("ref", this.reference, "pointer", pointer, "query", "hello"));
		assertThat(new GrepToolResultCallback(reader).call(args)).contains("\"offset\":3");
		assertThat(reader.call(input(3, pointer))).isEqualTo(TEXT.renderPage("hello", 3, 128).json());
		assertThat(reader.call(input(0, pointer))).contains("Unknown or expired reference");
	}

	@Test
	void alternatingSelectionsSeekUntilTheOldestPointerIsEvicted() {
		var store = mock(ToolResultStore.class);
		var reader = new ReadToolResultCallback("scope", store, TEXT, 128);
		var key = reader.key(this.reference);
		String doc = """
				["a","b","c","d","e","f","g","h","i"]
				""";
		when(store.openStream(key, 0)).thenAnswer(call -> stream(doc));
		when(store.openStream(key, 5)).thenReturn(stream(doc.substring(5)));

		for (int i = 0; i < 9; i++) {
			assertThat(reader.call(input(0, "/" + i)))
				.isEqualTo(TEXT.renderPage("abcdefghi".substring(i, i + 1), 0, 128).json());
		}
		assertThat(reader.call(input(0, "/1"))).isEqualTo(TEXT.renderPage("b", 0, 128).json());
		assertThat(reader.call(input(0, "/0"))).isEqualTo(TEXT.renderPage("a", 0, 128).json());
		verify(store, times(10)).openStream(key, 0);
		verify(store).openStream(key, 5);
	}

	@Test
	void concurrentSelectionsOnOneReaderKeepTheirOwnPointers() throws Exception {
		var store = mock(ToolResultStore.class);
		var reader = new ReadToolResultCallback("scope", store, TEXT, 128);
		var key = reader.key(this.reference);
		String prefix = "{\"a\":";
		String first = "\"界\",\"b\":";
		String second = "\"other\"}";
		String doc = prefix + first + second;
		when(store.openStream(key, 0)).thenReturn(stream(doc)).thenReturn(stream(doc));
		var entered = new CountDownLatch(1);
		var release = new CountDownLatch(1);
		when(store.openStream(key, prefix.length())).thenAnswer(call -> {
			entered.countDown();
			assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
			return stream(first + second);
		});
		long position = (prefix + first).getBytes(StandardCharsets.UTF_8).length;
		when(store.openStream(key, position)).thenReturn(stream(second));

		String a = input(0, "/a");
		String b = input(0, "/b");
		String expected = reader.call(a);
		assertThat(expected).contains("界");
		try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
			var blocked = workers.submit(() -> reader.call(a));
			try {
				assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
				var parallel = workers.submit(() -> reader.call(b));
				assertThat(parallel.get(5, TimeUnit.SECONDS)).contains("other");
			}
			finally {
				release.countDown();
			}
			assertThat(blocked.get(5, TimeUnit.SECONDS)).isEqualTo(expected);
			assertThat(reader.call(b)).contains("other");
		}
	}

	@Test
	void aFailedReopenCannotReturnThePreviousSelection() throws IOException {
		var store = mock(ToolResultStore.class);
		var reader = new ReadToolResultCallback("scope", store, TEXT, 128);
		var key = reader.key(this.reference);
		String prefix = "{\"a\":";
		String suffix = "\"private\"}";
		when(store.openStream(key, 0)).thenReturn(stream(prefix + suffix));
		var broken = InputStream.nullInputStream();
		broken.close();
		when(store.openStream(key, prefix.length())).thenReturn(Optional.of(broken)).thenReturn(stream(suffix));
		String args = input(0, "/a");
		String expected = reader.call(args);
		assertThat(expected).contains("private");
		assertThat(reader.call(args)).isEqualTo(ToolResultText.error("Tool result storage unavailable"));
		assertThat(reader.call(args)).isEqualTo(expected);
	}

	private static Optional<InputStream> stream(String value) {
		return Optional.of(new ByteArrayInputStream(value.getBytes(StandardCharsets.UTF_8)));
	}

	@ParameterizedTest
	@ValueSource(strings = { "\"text\"", "\"\"", "[ 1.20, \"界\" ]", "{\"a\":2,\"b\":true}", "1.200", "null", "false" })
	void repeatedSelectionsKeepJsonSemanticsAndRejectMalformedSuffixes(String value) {
		String doc = "{\"a\":" + value + ",\"b\":\"other\"}";
		var reader = reader(doc);
		String args = input(0, "/a");
		String first = reader.call(args);
		assertThat(first).contains("\"content\"");
		assertThat(reader.call(args)).isEqualTo(first);
		assertThat(reader.call(input(0, "/b"))).contains("other");

		var invalid = reader(doc + " invalid");
		assertThat(invalid.call(args)).contains("Invalid JSON");
		assertThat(invalid.call(args)).contains("Invalid JSON");
	}

	@Test
	void positionsAreScopedToOneResult() {
		var store = new FileSystemToolResultStore(this.directory);
		var reader = new ReadToolResultCallback("scope", store, TEXT, 128);
		var other = UUID.randomUUID();
		store.save(reader.key(this.reference), "{\"a\":\"first\"}", Instant.now().plusSeconds(120));
		store.save(reader.key(other), "{\"b\":\"second\",\"a\":\"third\"}", Instant.now().plusSeconds(120));
		assertThat(reader.call(input(0, "/a"))).contains("first");
		assertThat(reader.call(ToolResultText.JSON.writeValueAsString(Map.of("ref", other, "pointer", "/a"))))
			.contains("third");
	}

	@Test
	void acceptsExplicitNullsFromStrictToolSchemas() {
		var reader = reader("hello");
		String input = """
				{"ref":"%s","offset":null,"pointer":null,"query":null}
				""".formatted(this.reference);
		assertThat(reader.call(input)).contains("\"content\":\"hello\"");
	}

	@ParameterizedTest
	@ValueSource(strings = { "1.5", "9999999999", "true", "\"5\"", "-1" })
	void rejectsLossyOffsets(String offset) {
		var reader = reader("hello there");
		assertThat(reader.call("{\"ref\":\"" + this.reference + "\",\"offset\":" + offset + "}"))
			.contains("Invalid offset");
	}

	@Test
	void sequentialPagesUseOnlyBoundedReadsAndRetainAbsoluteUnicodeOffsets() {
		byte[] source = "界🚀\n".repeat(150000).getBytes(StandardCharsets.UTF_8);
		var store = new ToolResultStore() {
			public void save(ToolResultKey key, String content, Instant expiry) {
				throw new AssertionError();
			}

			public void deleteExpired() {
				throw new AssertionError();
			}

			public Optional<String> find(ToolResultKey key) {
				throw new AssertionError("Full read");
			}

			public Optional<byte[]> read(ToolResultKey key, long offset, int length) {
				assertThat(length).isLessThan(1600);
				return Optional.of(Arrays.copyOfRange(source, (int) offset, (int) offset + length));
			}
		};
		var reader = new ReadToolResultCallback("scope", store, TEXT, 128);
		int offset = 0;
		var result = new StringBuilder();
		for (int i = 0; i < 10; i++) {
			var page = ToolResultText.JSON.readTree(reader
				.call(ToolResultText.JSON.writeValueAsString(Map.of("ref", this.reference, "offset", offset))));
			assertThat(page.get("offset").intValue()).isEqualTo(offset);
			result.append(page.get("content").asString());
			offset = page.get("nextOffset").intValue();
			assertThat(offset).isEqualTo(result.length());
		}
		assertThat("界🚀\n".repeat(offset)).startsWith(result.toString());
	}

	@Test
	void jumpingBackAfterASequentialReadAndSwitchingPointersUsesTheRequestedText() {
		var reader = reader("{\"text\":\"開始🚀" + "bonjour ".repeat(500) + "\"}");
		var first = ToolResultText.JSON.readTree(reader.call(input(0, "")));
		int next = first.get("nextOffset").intValue();
		assertThat(reader.call(input(next, "/text")))
			.isEqualTo(TEXT.renderPage(("開始🚀" + "bonjour ".repeat(500)).substring(next), next, 128).json());
		assertThat(reader.call(input(2, ""))).contains("text");
		assertThat(reader.call(input(0, ""))).isEqualTo(first.toString());
	}

	private String input(int offset, String pointer) {
		return ToolResultText.JSON
			.writeValueAsString(Map.of("ref", this.reference, "offset", offset, "pointer", pointer));
	}

	private ReadToolResultCallback reader(String content) {
		var store = new FileSystemToolResultStore(this.directory);
		var reader = new ReadToolResultCallback("scope", store, TEXT, 128);
		store.save(reader.key(this.reference), content, Instant.now().plusSeconds(120));
		return reader;
	}

}
