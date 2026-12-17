package io.github.mattserra06.ai.toolresult.jdbc;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import tools.jackson.databind.json.JsonMapper;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tokenizer.JTokkitTokenCountEstimator;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import io.github.mattserra06.ai.toolresult.ToolResultAdvisor;
import io.github.mattserra06.ai.toolresult.ToolResultLimits;
import io.github.mattserra06.ai.toolresult.ToolResultProcessor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

@EnabledIfEnvironmentVariable(named = "TOOL_RESULTS_TEST_POSTGRES_URL", matches = "jdbc:postgresql:.*")
class PostgreSqlRetrievalTests {

	private static final JsonMapper JSON = new JsonMapper();

	@ParameterizedTest
	@CsvSource({ "false, false", "true, false", "true, true" })
	void searchesTheSavedResultAndReadsAtTheMatchWithoutStreaming(boolean includeContext, boolean group) {
		var source = new DriverManagerDataSource(System.getenv("TOOL_RESULTS_TEST_POSTGRES_URL"),
				System.getenv("TOOL_RESULTS_TEST_POSTGRES_USER"), System.getenv("TOOL_RESULTS_TEST_POSTGRES_PASSWORD"));
		new TransactionTemplate(new JdbcTransactionManager(source)).executeWithoutResult(status -> {
			var jdbc = new JdbcTemplate(source);
			jdbc.execute("""
					CREATE TEMPORARY TABLE AI_TOOL_RESULT (
					    RESULT_KEY VARCHAR(64) PRIMARY KEY, CONTENT BYTEA NOT NULL, EXPIRES_AT BIGINT NOT NULL
					) ON COMMIT DROP
					""");
			jdbc.execute("ALTER TABLE AI_TOOL_RESULT ALTER COLUMN CONTENT SET STORAGE EXTERNAL");
			var store = spy(new JdbcToolResultStore(source));
			var processor = new ToolResultProcessor(store, new JTokkitTokenCountEstimator(),
					ToolResultLimits.defaults());
			var client = ChatClient.builder(new LookupModel(includeContext, group))
				.defaultAdvisors(ToolResultAdvisor.builder(processor).build())
				.build();
			var orders = new Orders();
			assertThat(client.prompt().user("Find the failed order").tools(orders).call().content())
				.isEqualTo("failed order 42");
			assertThat(orders.calls.get()).isOne();
			if (includeContext) {
				verify(store).searchWithContext(any(), any(), anyInt());
			}
			else {
				verify(store).search(any(), any());
			}
			verify(store).read(any(), anyLong(), eq(8194));
			verify(store, never()).openStream(any(), anyLong());
		});
	}

	static class Orders {

		final AtomicInteger calls = new AtomicInteger();

		@Tool(description = "List all orders")
		public String orders() {
			this.calls.incrementAndGet();
			return "paid\n".repeat(30000) + "failed order 42\nfailed order 43";
		}

	}

	// Follow the model-visible reference and offset without accessing the stored text.
	private static final class LookupModel implements ChatModel {

		private final boolean includeContext;

		private final boolean group;

		private String reference;

		LookupModel(boolean includeContext, boolean group) {
			this.group = group;
			this.includeContext = includeContext;
		}

		@Override
		public ChatOptions getOptions() {
			return ToolCallingChatOptions.builder().build();
		}

		@Override
		public ChatResponse call(Prompt prompt) {
			if (!(prompt.getInstructions().getLast() instanceof ToolResponseMessage results)) {
				return invoke("orders", Map.of());
			}
			var row = results.getResponses().getFirst();
			var data = JSON.readTree(row.responseData());
			return switch (row.name()) {
				case "orders" -> {
					this.reference = data.get("ref").asString();
					yield invoke("grep_tool_result", Map.of("ref", this.reference, "query", "failed", "before",
							this.includeContext ? 1 : 0, "group", this.group));
				}
				case "grep_tool_result" -> {
					int offset = data.at(this.group ? "/matches/0/offsets/0" : "/matches/0/offset").asInt();
					if (this.group) {
						assertThat(data.get("matches").size()).isOne();
						assertThat(data.at("/matches/0/offsets/1").asInt())
							.isEqualTo(offset + "failed order 42\\n".length());
						assertThat(data.at("/matches/0/content").asString()).contains("failed order 43");
					}
					assertThat(offset).isGreaterThan(65536);
					if (this.includeContext) {
						assertThat(data.at("/matches/0/content").asString()).startsWith("paid\\nfailed order 42");
						assertThat(data.at("/matches/0/contentOffset").asInt()).isEqualTo(offset - 6);
						offset = data.at("/matches/0/contentOffset").asInt();
					}
					yield invoke("read_tool_result", Map.of("ref", this.reference, "offset", offset));
				}
				case "read_tool_result" -> {
					assertThat(data.get("content").asString())
						.startsWith(this.includeContext ? "paid\\nfailed order 42" : "failed order 42");
					yield new ChatResponse(
							List.of(new Generation(AssistantMessage.builder().content("failed order 42").build())));
				}
				default -> throw new AssertionError(row.name());
			};
		}

		private ChatResponse invoke(String name, Map<String, Object> arguments) {
			var call = new AssistantMessage.ToolCall(name, "function", name, JSON.writeValueAsString(arguments));
			return new ChatResponse(
					List.of(new Generation(AssistantMessage.builder().toolCalls(List.of(call)).build())));
		}

	}

}
