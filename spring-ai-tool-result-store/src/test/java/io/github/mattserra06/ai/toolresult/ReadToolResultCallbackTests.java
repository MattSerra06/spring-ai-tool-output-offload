package io.github.mattserra06.ai.toolresult;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Arrays;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.tokenizer.JTokkitTokenCountEstimator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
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
