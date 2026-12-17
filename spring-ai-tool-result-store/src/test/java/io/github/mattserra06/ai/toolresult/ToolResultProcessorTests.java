package io.github.mattserra06.ai.toolresult;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolExecutionResult;
import org.springframework.ai.tokenizer.JTokkitTokenCountEstimator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;

class ToolResultProcessorTests {

	private static final JTokkitTokenCountEstimator ESTIMATOR = new JTokkitTokenCountEstimator();

	private static final ToolResultLimits LIMITS = new ToolResultLimits(400, 600, 128, 160, Duration.ofMinutes(5));

	@TempDir
	Path directory;

	private ToolResultProcessor processor() {
		return new ToolResultProcessor(new FileSystemToolResultStore(this.directory), ESTIMATOR, LIMITS);
	}

	private ToolExecutionResult batch(String... values) {
		return toolResults("same", values);
	}

	private ToolExecutionResult toolResults(String name, String... values) {
		var builder = ToolResponseMessage.builder().metadata(Map.of("test", 42));
		for (String value : values) {
			builder
				.result(new ToolResultPart(null, name, List.of(TextPart.of(value)), true, null, Map.of("kept", "yes")));
		}
		List<Message> messages = List.of(AssistantMessage.builder().content("previous").build(), builder.build());
		return ToolExecutionResult.builder().conversationHistory(messages).returnDirect(false).build();
	}

	private Prompt prompt(ReadToolResultCallback reader) {
		return new Prompt("test", ToolCallingChatOptions.builder().toolCallbacks(reader).build());
	}

	private List<String> texts(ToolExecutionResult result) {
		return ((ToolResponseMessage) result.conversationHistory().getLast()).getResponses()
			.stream()
			.map(ToolResponseMessage.ToolResponse::responseData)
			.toList();
	}

	@Test
	void keepsAnExactDefaultResultInlineAndStoresOneExtraToken() {
		var processor = new ToolResultProcessor(new FileSystemToolResultStore(this.directory), ESTIMATOR,
				ToolResultLimits.defaults());
		var prompt = prompt(processor.reader("scope"));
		String atLimit = " x".repeat(8192);
		assertThat(texts(processor.process(prompt, batch(atLimit)))).containsExactly(atLimit);
		assertThat(texts(processor.process(prompt, batch(atLimit + " x"))).getFirst()).contains("read_tool_result");
	}

	@Test
	void enforcesTheDefaultBatchBudgetEvenWhenEachResultFits() {
		var processor = new ToolResultProcessor(new FileSystemToolResultStore(this.directory), ESTIMATOR,
				ToolResultLimits.defaults());
		var prompt = prompt(processor.reader("scope"));
		String first = " x".repeat(8192);
		String second = " y".repeat(8191);
		assertThat(texts(processor.process(prompt, batch(first, second, " z")))).containsExactly(first, second, " z");
		var results = texts(processor.process(prompt, batch(first, second, " z z")));
		assertThat(results.getFirst()).contains("read_tool_result");
		assertThat(results.subList(1, 3)).containsExactly(second, " z z");
	}

	@Test
	void appliesBudgetsToAnOrdinaryToolNamedToolSearchTool() {
		var processor = processor();
		var result = processor.process(prompt(processor.reader("a")), toolResults("toolSearchTool", " x".repeat(900)));
		assertThat(texts(result).getFirst()).contains("read_tool_result");
	}

	@Test
	void rejectsMalformedScopeInsteadOfAliasingAQuestionMark() {
		assertThatThrownBy(() -> ToolResultKey.of("user-\uD800", UUID.randomUUID()))
			.isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void aCompactReferenceCanSaveASmallBatchWithoutDiscardingTheOtherResults() {
		var limits = new ToolResultLimits(255, 255, 128, 128, Duration.ofMinutes(1));
		var processor = new ToolResultProcessor(new FileSystemToolResultStore(this.directory), ESTIMATOR, limits);
		var reader = processor.reader("scope");
		var values = List.of(" x".repeat(100), " y".repeat(100), " z".repeat(100));
		var rows = texts(processor.process(prompt(reader), batch(values.toArray(String[]::new))));
		assertThat(rows.subList(1, 3)).isEqualTo(values.subList(1, 3));
		assertThat(rows.stream().mapToInt(ESTIMATOR::estimate).sum()).isLessThanOrEqualTo(255);
		var ref = ToolResultText.JSON.readTree(rows.getFirst()).get("ref").asString();
		var page = reader.call(ToolResultText.JSON.writeValueAsString(Map.of("ref", ref)));
		assertThat(ToolResultText.JSON.readTree(page).get("content").asString()).isEqualTo(values.getFirst());
	}

	@Test
	void reportsOnlyTheCountedPrefixAndStoresTheWholeResultWithoutDisplacingSmallResults() {
		var store = new FileSystemToolResultStore(this.directory);
		var processor = new ToolResultProcessor(store, ESTIMATOR, LIMITS);
		var reader = processor.reader("scope");
		String first = " x".repeat(ToolResultTokenCounter.WINDOW / 2);
		String raw = first + "🚀" + first;
		String small = " y".repeat(LIMITS.maxResultTokens());
		var rows = texts(processor.process(prompt(reader), batch(raw, small)));
		assertThat(rows.getLast()).isEqualTo(small);
		assertThat(ESTIMATOR.estimate(rows.getFirst())).isLessThanOrEqualTo(LIMITS.previewTokens());
		var preview = ToolResultText.JSON.readTree(rows.getFirst());
		assertThat(preview.has("estimatedTokens")).isFalse();
		assertThat(preview.get("estimatedTokensAtLeast").asInt()).isEqualTo(ESTIMATOR.estimate(first));
		assertThat(preview.get("countedChars").asInt()).isEqualTo(first.length());
		var ref = UUID.fromString(preview.get("ref").asString());
		assertThat(store.find(reader.key(ref))).contains(raw);
	}

	@Test
	void sharedPrefixesStillHaveIndependentReferencesPreviewsAndStoredValues() {
		var store = new FileSystemToolResultStore(this.directory);
		var processor = new ToolResultProcessor(store, ESTIMATOR, LIMITS);
		var reader = processor.reader("scope");
		String first = " x".repeat(ToolResultTokenCounter.WINDOW / 2 - 1) + "a";
		String prefix = first + "🚀";
		var tails = List.of(" tail one", " tail two", " tail three");
		var inputs = List.of(prefix + tails.get(0), prefix + tails.get(1), first + "b" + tails.get(2));
		var rows = texts(processor.process(prompt(reader), batch(inputs.toArray(String[]::new))));
		for (int i = 0; i < inputs.size(); i++) {
			var preview = ToolResultText.JSON.readTree(rows.get(i));
			var ref = UUID.fromString(preview.get("ref").asString());
			assertThat(store.find(reader.key(ref))).contains(inputs.get(i));
			assertThat(preview.get("preview").asString()).endsWith(tails.get(i));
			assertThat(preview.get("countedChars").asInt()).isEqualTo(i == 2 ? first.length() + 1 : first.length());
		}
	}

	@Test
	void measuresRepeatedResultsIndividuallyWithACustomEstimator() {
		var estimator = new JTokkitTokenCountEstimator() {
			private int calls;

			@Override
			public int estimate(String text) {
				return text.equals("same") ? ++this.calls * 250 : super.estimate(text);
			}
		};
		var processor = new ToolResultProcessor(new FileSystemToolResultStore(this.directory), estimator, LIMITS);
		var rows = texts(processor.process(prompt(processor.reader("a")), batch("same", "same")));
		assertThat(rows.getFirst()).isEqualTo("same");
		assertThat(rows.getLast()).contains("read_tool_result");
	}

	@Test
	void preservesLongResultsThatFitAndGivesFullEstimatesAfterTheLastWindow() {
		String first = " x".repeat(ToolResultTokenCounter.WINDOW / 2);
		int limit = ESTIMATOR.estimate(first) + 1;
		var limits = new ToolResultLimits(limit, limit, 256, 256, Duration.ofMinutes(1));
		var processor = new ToolResultProcessor(new FileSystemToolResultStore(this.directory), ESTIMATOR, limits);
		var prompt = prompt(processor.reader("a"));
		var exact = batch(first + " y");
		assertThat(processor.process(prompt, exact)).isSameAs(exact);
		assertThat(this.directory).isEmptyDirectory();
		var preview = ToolResultText.JSON.readTree(texts(processor.process(prompt, batch(first + " y z"))).getFirst());
		assertThat(preview.get("estimatedTokens").asInt()).isEqualTo(limit + 1);
		assertThat(preview.has("estimatedTokensAtLeast")).isFalse();
		assertThat(preview.has("countedChars")).isFalse();
	}

	@Test
	void returnsARetryForExcessParallelReadsWithoutStoringThePages() {
		var processor = processor();
		var pages = toolResults(ReadToolResultCallback.NAME, " x".repeat(160), " a".repeat(160), " b".repeat(160),
				" c".repeat(160));
		var rows = texts(processor.process(prompt(processor.reader("a")), pages));
		assertThat(rows.getFirst()).contains("Read fewer pages");
		assertThat(rows.subList(1, 4)).isEqualTo(texts(pages).subList(1, 4));
		assertThat(this.directory).isEmptyDirectory();
	}

	@Test
	void aCustomEstimatorCannotLetOversizedReferencesEscapeThePreviewBudget() {
		var estimator = new JTokkitTokenCountEstimator() {
			@Override
			public int estimate(String text) {
				return text.length() * 2;
			}
		};
		var processor = new ToolResultProcessor(new FileSystemToolResultStore(this.directory), estimator, LIMITS);
		var input = batch(" x".repeat(900));
		assertThatThrownBy(() -> processor.process(prompt(processor.reader("a")), input))
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("preview-tokens");
		assertThat(this.directory).isEmptyDirectory();
	}

	@Test
	void rejectsOnlyBatchesThatCannotFitEvenWithCompactReferences() {
		var processor = processor();
		var input = batch(java.util.Collections.nCopies(40, " x".repeat(160)).toArray(String[]::new));
		assertThatThrownBy(() -> processor.process(prompt(processor.reader("a")), input))
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("Tools have already run");
		assertThat(this.directory).isEmptyDirectory();
	}

	@Test
	void retainsAllReferencesEvenWhenThePreviewsAloneExceedTheBudget() {
		var processor = processor();
		var reader = processor.reader("scope");
		var batch = batch(java.util.Collections.nCopies(8, " x".repeat(900)).toArray(String[]::new));
		List<String> rows = texts(processor.process(prompt(reader), batch));
		assertThat(rows).hasSize(8).doesNotHaveDuplicates();
		assertThat(rows.stream().mapToInt(ESTIMATOR::estimate).sum()).isLessThanOrEqualTo(600);
		assertThat(rows).allSatisfy(row -> {
			assertThat(row).contains("read_tool_result");
			String ref = ToolResultText.JSON.readTree(row).get("ref").asString();
			assertThat(reader.call(ToolResultText.JSON.writeValueAsString(Map.of("ref", ref)))).contains("nextOffset");
		});
	}

	@Test
	void reservedTokensInToolDataDoNotBreakTheLoop() {
		var processor = processor();
		var reader = processor.reader("scope");
		String raw = "<|endoftext|><|fim_prefix|>" + " phrase".repeat(900);
		var preview = texts(processor.process(prompt(reader), batch(raw))).getFirst();
		assertThat(preview).contains("<|endoftext|><|fim_prefix|>", "read_tool_result");
		String ref = ToolResultText.JSON.readTree(preview).get("ref").asString();
		var page = reader.call(ToolResultText.JSON.writeValueAsString(Map.of("ref", ref)));
		assertThat(page).contains("<|endoftext|><|fim_prefix|>", "nextOffset");
		assertThat(new ToolResultText(ESTIMATOR).count(page)).isLessThanOrEqualTo(LIMITS.pageTokens());
	}

	@Test
	void keepsSmallResultsAndRewritesOnlyLargestInAnOversizedBatch() {
		var processor = processor();
		var prompt = prompt(processor.reader("a"));
		var small = batch("small");
		assertThat(processor.process(prompt, small)).isSameAs(small);
		var original = batch(" ok".repeat(195), " ok".repeat(300), " ok".repeat(170));
		var result = processor.process(prompt, original);
		var rows = texts(result);
		assertThat(rows.get(0)).isEqualTo(texts(original).get(0));
		assertThat(rows.get(1)).contains("read_tool_result");
		assertThat(rows.get(2)).isEqualTo(texts(original).get(2));
		assertThat(rows.stream().mapToInt(ESTIMATOR::estimate).sum()).isLessThanOrEqualTo(600);
		assertThat(result.conversationHistory().getFirst()).isSameAs(original.conversationHistory().getFirst());
		var message = (ToolResponseMessage) result.conversationHistory().getLast();
		assertThat(message.getMetadata()).containsEntry("test", 42);
		assertThat(message.getResults().get(1).id()).isNull();
		assertThat(message.getResults().get(1).isError()).isTrue();
		assertThat(message.getResults().get(1).attributes()).containsEntry("kept", "yes");
	}

	@Test
	void roundTripsOneLongUnicodeLineIncludingEscapesWithoutBreakingSurrogates() {
		var processor = processor();
		var reader = processor.reader("a");
		String raw = "🚀\\\"東京 / é".repeat(170);
		String preview = texts(processor.process(prompt(reader), batch(raw))).getFirst();
		assertThat(ESTIMATOR.estimate(preview)).isLessThanOrEqualTo(128);
		String ref = ToolResultText.JSON.readTree(preview).get("ref").asString();
		StringBuilder collected = new StringBuilder();
		int offset = 0;
		do {
			String page = reader.call(ToolResultText.JSON.writeValueAsString(Map.of("ref", ref, "offset", offset)));
			assertThat(ESTIMATOR.estimate(page)).isLessThanOrEqualTo(160);
			var parsed = ToolResultText.JSON.readTree(page);
			collected.append(parsed.get("content").asString());
			int next = parsed.path("nextOffset").asInt(-1);
			assertThat(next == -1 || next > offset).isTrue();
			offset = next;
		}
		while (offset != -1);
		assertThat(collected.toString()).isEqualTo(raw);
		String request = ToolResultText.JSON.writeValueAsString(Map.of("ref", ref));
		assertThat(processor.reader("b").call(request)).contains("Unknown or expired");
	}

	@Test
	void jsonPointerPreservesPrecisionAndScaleOfDecimalValues() {
		var processor = processor();
		var reader = processor.reader("scope");
		var decimal = "0.123456789012345678900";
		String raw = "{\"price\":" + decimal + ",\"description\":\"" + " x".repeat(900) + "\"}";
		String preview = texts(processor.process(prompt(reader), batch(raw))).getFirst();
		String ref = ToolResultText.JSON.readTree(preview).get("ref").asString();
		var page = reader.call(ToolResultText.JSON.writeValueAsString(Map.of("ref", ref, "pointer", "/price")));
		assertThat(ToolResultText.JSON.readTree(page).get("content").asString()).isEqualTo(decimal);
	}

	@Test
	void handlesStructuredMcpContentSearchAndInvalidInput() {
		var processor = processor();
		var reader = processor.reader("a");
		String value = ToolResultText.JSON.writeValueAsString(
				Map.of("structuredContent", Map.of("orders", List.of("first", " middle".repeat(700), "last value"))));
		var preview = ToolResultText.JSON.readTree(texts(processor.process(prompt(reader), batch(value))).getFirst());
		String ref = preview.get("ref").asString();
		assertThat(reader
			.call(ToolResultText.JSON.writeValueAsString(Map.of("ref", ref, "pointer", "/structuredContent/orders/2"))))
			.contains("last value");
		assertThat(reader.call(ToolResultText.JSON.writeValueAsString(Map.of("ref", ref, "query", "last value"))))
			.contains("last value");
		assertThat(reader.call(ToolResultText.JSON.writeValueAsString(Map.of("ref", ref, "offset", -1))))
			.contains("error");
		assertThat(reader.call("{\"ref\":\"../../secret\"}")).contains("error");
	}

	private ToolResultStore failingStore() {
		return new ToolResultStore() {
			public void save(ToolResultKey key, String value, Instant expiry) {
				throw new IllegalStateException();
			}

			public Optional<String> find(ToolResultKey key) {
				return Optional.empty();
			}

			public void deleteExpired() {
			}
		};
	}

	private ToolExecutionResult actionAndPage(String action, String name, String page) {
		var message = ToolResponseMessage.builder()
			.result(new ToolResultPart("1", "save", List.of(TextPart.of(action)), false, null, Map.of()))
			.result(new ToolResultPart("2", name, List.of(TextPart.of(page)), false, null, Map.of()))
			.build();
		return ToolExecutionResult.builder().conversationHistory(List.of(message)).returnDirect(false).build();
	}

	@ParameterizedTest
	@ValueSource(strings = { ReadToolResultCallback.NAME, GrepToolResultCallback.NAME })
	void preservesAnActionWhenARetryablePageCanBeReducedDuringAnOutage(String name) {
		var limits = new ToolResultLimits(200, 200, 128, 150, Duration.ofMinutes(1));
		var processor = new ToolResultProcessor(failingStore(), ESTIMATOR, limits);
		String action = " x".repeat(150);
		String page = " y".repeat(150);
		assertThat(ESTIMATOR.estimate(action)).isEqualTo(150);
		assertThat(ESTIMATOR.estimate(page)).isEqualTo(150);
		var rows = texts(processor.process(prompt(processor.reader("a")), actionAndPage(action, name, page)));
		assertThat(rows.getFirst()).isEqualTo(action);
		assertThat(rows.getLast()).contains("Read fewer pages");
		assertThat(rows.stream().mapToInt(ESTIMATOR::estimate).sum()).isLessThanOrEqualTo(200);
	}

	@Test
	void leavesThePageIntactWhenTheMandatoryReferenceMakesRoomForIt() {
		var processor = processor();
		String page = " y".repeat(150);
		var input = actionAndPage(" x".repeat(900), ReadToolResultCallback.NAME, page);
		var rows = texts(processor.process(prompt(processor.reader("a")), input));
		assertThat(rows.getFirst()).contains("read_tool_result");
		assertThat(rows.getLast()).isEqualTo(page);
	}

	@ParameterizedTest
	@ValueSource(booleans = { true, false })
	void metricsFailuresCannotHideSavedResults(boolean failRegistration) {
		var registry = new SimpleMeterRegistry() {
			@Override
			public DistributionSummary summary(String name, String... tags) {
				if (failRegistration) {
					throw new IllegalStateException("Registration failed");
				}
				var summary = mock(DistributionSummary.class);
				doThrow(new IllegalStateException("Recording failed")).when(summary).record(anyDouble());
				return summary;
			}
		};
		var store = new FileSystemToolResultStore(this.directory);
		var processor = new ToolResultProcessor(store, ESTIMATOR, LIMITS, Clock.systemUTC(), registry);
		var reader = processor.reader("scope");
		var input = " abc".repeat(900);
		var preview = texts(processor.process(prompt(reader), batch(input))).getFirst();
		var ref = UUID.fromString(ToolResultText.JSON.readTree(preview).get("ref").asString());
		assertThat(store.find(reader.key(ref))).contains(input);
	}

	@Test
	void countsFailedWritesWithoutClaimingAnySavings() {
		var registry = new SimpleMeterRegistry();
		var processor = new ToolResultProcessor(failingStore(), ESTIMATOR, LIMITS, Clock.systemUTC(), registry);
		var result = processor.process(prompt(processor.reader("a")), batch(" z".repeat(500)));
		assertThat(texts(result).getFirst()).contains("recoverable");
		assertThat(registry.get("spring.ai.tool.result.storage.failures").tag("operation", "save").counter().count())
			.isOne();
		assertThat(registry.get("spring.ai.tool.result.stored.chars").summary().count()).isZero();
		assertThat(registry.get("spring.ai.tool.result.reduced.tokens").summary().count()).isZero();
	}

	@Test
	void writeFailureNeverAdvertisesANonexistentReference() {
		var processor = new ToolResultProcessor(failingStore(), ESTIMATOR, LIMITS);
		String notice = texts(processor.process(prompt(processor.reader("a")), batch(" z".repeat(500)))).getFirst();
		assertThat(notice).contains("\"recoverable\":false").doesNotContain("\"ref\"");
		assertThat(ESTIMATOR.estimate(notice)).isLessThanOrEqualTo(128);
		var multiple = batch(java.util.Collections.nCopies(8, " x".repeat(900)).toArray(String[]::new));
		var rows = texts(processor.process(prompt(processor.reader("a")), multiple));
		assertThat(rows).allSatisfy(row -> assertThat(row).contains("\"recoverable\":false").doesNotContain("\"ref\""));
		assertThat(rows.stream().mapToInt(ESTIMATOR::estimate).sum()).isLessThanOrEqualTo(LIMITS.maxBatchTokens());
	}

	@Test
	void keepsLaterActionResultsWhenAStorageFailureFreesEnoughSpace() {
		var processor = new ToolResultProcessor(failingStore(), ESTIMATOR, LIMITS);
		String first = " a".repeat(300);
		String second = " b".repeat(280);
		// A reference plus 580 tokens exceeds the budget. A failure notice fits.
		var batch = batch(" z".repeat(500), first, second);
		var rows = texts(processor.process(prompt(processor.reader("a")), batch));
		assertThat(rows.getFirst()).contains("\"recoverable\":false");
		assertThat(rows.subList(1, 3)).containsExactly(first, second);
		assertThat(rows.stream().mapToInt(ESTIMATOR::estimate).sum()).isLessThanOrEqualTo(LIMITS.maxBatchTokens());
	}

	@Test
	void rejectsImpossibleLimits() {
		assertThatThrownBy(() -> new ToolResultLimits(200, 190, 128, 128, Duration.ofMinutes(1)))
			.isInstanceOf(IllegalArgumentException.class);
	}

}
