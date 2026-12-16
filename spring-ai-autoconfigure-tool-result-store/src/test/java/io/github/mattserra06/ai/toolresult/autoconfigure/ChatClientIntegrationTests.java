package io.github.mattserra06.ai.toolresult.autoconfigure;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import reactor.core.publisher.Flux;
import tools.jackson.databind.json.JsonMapper;

import org.springframework.ai.chat.client.AdvisorParams;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.ToolCallingAdvisor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.mcp.SyncMcpToolCallback;
import org.springframework.ai.model.chat.client.autoconfigure.ChatClientAutoConfiguration;
import org.springframework.ai.model.tool.ToolCallDecisions;
import org.springframework.ai.model.tool.ToolCallLimitExceededException;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.autoconfigure.ToolCallingAutoConfiguration;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import io.github.mattserra06.ai.toolresult.ToolResultScopeResolver;
import io.github.mattserra06.ai.toolresult.ToolResultStore;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ChatClientIntegrationTests {

	private static final JsonMapper JSON = new JsonMapper();

	private static final String BIG = " Spring AI".repeat(900);

	@TempDir
	Path directory;

	@Test
	void manualToolDispatchDoesNotExposeRetrievalTools() {
		var invocations = new AtomicInteger();
		var model = new ChatModel() {
			@Override
			public ChatOptions getOptions() {
				return ToolCallingChatOptions.builder().build();
			}

			@Override
			public ChatResponse call(Prompt prompt) {
				invocations.incrementAndGet();
				var options = (ToolCallingChatOptions) prompt.getOptions();
				assertThat(options.getToolCallbacks()).extracting(c -> c.getToolDefinition().name())
					.containsExactlyInAnyOrder("local", "direct");
				return new ChatResponse(List.of(new Generation(AssistantMessage.builder().content("manual").build())));
			}
		};
		context(model).run(ctx -> {
			String result = ctx.getBean(ChatClient.Builder.class)
				.build()
				.prompt()
				.user("test")
				.tools(new LocalTools())
				.advisors(AdvisorParams.toolCallingAdvisorAutoRegister(false))
				.call()
				.content();
			assertThat(result).isEqualTo("manual");
			assertThat(invocations.get()).isOne();
		});
	}

	@ParameterizedTest
	@ValueSource(strings = { "read_tool_result", "grep_tool_result" })
	void rejectsReservedNamesBeforeCallingTheModel(String name) {
		var callback = mock(ToolCallback.class);
		when(callback.getToolDefinition()).thenReturn(ToolDefinition.builder()
			.name(name)
			.description("conflict")
			.inputSchema("{\"type\":\"object\"}")
			.build());
		var model = new ScriptedModel("normal");
		context(model).run(ctx -> {
			var client = ctx.getBean(ChatClient.Builder.class).build();
			assertThatThrownBy(() -> client.prompt().user("test").tools(callback).call().content())
				.isInstanceOf(IllegalStateException.class)
				.hasMessageContaining(name)
				.hasMessageContaining("reserved");
			assertThat(model.calls).isZero();
		});
	}

	@ParameterizedTest
	@CsvSource({ "false,read_tool_result", "true,read_tool_result", "false,grep_tool_result", "true,grep_tool_result" })
	void onlyAuthorizedScopesCanReuseReferences(boolean sharedScope, String tool) {
		var application = context(new RetrievalModel(tool))
			.withPropertyValues("spring.ai.tool-result-store.max-result-tokens=600");
		if (sharedScope) {
			application = application.withBean(ToolResultScopeResolver.class,
					() -> request -> (String) request.context().get("authorizedToolResultScope"));
		}
		application.run(ctx -> {
			var client = ctx.getBean(ChatClient.Builder.class).build();
			String preview = request(client, "store", "alice");
			String ref = JSON.readTree(preview).get("ref").asString();
			String result = request(client, ref, "alice");
			if (!sharedScope) {
				assertThat(result).contains("Unknown or expired").doesNotContain("needle");
				return;
			}
			assertThat(request(client, ref, "bob")).contains("Unknown or expired").doesNotContain("needle");
			if (tool.equals("read_tool_result")) {
				assertThat(JSON.readTree(result).get("content").asString()).startsWith("needle");
			}
			else {
				var matches = JSON.readTree(result).get("matches");
				assertThat(matches.size()).isEqualTo(2);
				assertThat(matches.get(0).get("content").asString()).contains("needle");
				assertThat(matches.get(1).get("content").asString()).contains("needle");
				assertThat(matches.get(1).get("offset").asInt() - matches.get(0).get("offset").asInt())
					.isEqualTo("needle".length() + BIG.length());
			}
		});
	}

	@ParameterizedTest
	@CsvSource({ "read_tool_result,read", "grep_tool_result,grep" })
	void recordsStorageAndRetrievalWithOnlyFixedOperationTags(String tool, String operation) {
		context(new RetrievalModel(tool)).withBean(SimpleMeterRegistry.class, SimpleMeterRegistry::new)
			.withBean(ToolResultScopeResolver.class, () -> request -> "shared")
			.withPropertyValues("spring.ai.tool-result-store.max-result-tokens=600")
			.run(ctx -> {
				var client = ctx.getBean(ChatClient.Builder.class).build();
				var preview = JSON.readTree(request(client, "store", "alice"));
				assertThat(request(client, preview.get("ref").asString(), "alice")).contains("needle");
				var registry = ctx.getBean(SimpleMeterRegistry.class);
				assertThat(registry.get("spring.ai.tool.result.duration").tag("operation", "save").timer().count())
					.isOne();
				assertThat(registry.get("spring.ai.tool.result.duration").tag("operation", operation).timer().count())
					.isOne();
				assertThat(registry.get("spring.ai.tool.result.stored.chars").summary().totalAmount())
					.isGreaterThan(BIG.length());
				assertThat(registry.get("spring.ai.tool.result.reduced.tokens").summary().totalAmount())
					.isGreaterThan(0);
				registry.getMeters()
					.stream()
					.map(meter -> meter.getId())
					.filter(id -> id.getName().startsWith("spring.ai.tool.result."))
					.forEach(id -> assertThat(id.getTags()).allSatisfy(tag -> {
						assertThat(tag.getKey()).isEqualTo("operation");
						assertThat(tag.getValue()).isIn("save", "read", "grep", "retrieve");
					}));
			});
	}

	@Test
	void configuredSearchLimitReturnsAContinuationBeforeTheFirstMatch() {
		context(new RetrievalModel("grep_tool_result"))
			.withBean(ToolResultScopeResolver.class, () -> request -> "shared")
			.withPropertyValues("spring.ai.tool-result-store.max-result-tokens=600",
					"spring.ai.tool-result-store.max-scan-chars=64")
			.run(ctx -> {
				var client = ctx.getBean(ChatClient.Builder.class).build();
				var preview = JSON.readTree(request(client, "store", "alice"));
				var page = JSON.readTree(request(client, preview.get("ref").asString(), "alice"));
				assertThat(page.get("matches").size()).isZero();
				assertThat(page.get("nextOffset").asInt()).isEqualTo(64);
			});
	}

	private String request(ChatClient client, String message, String scope) {
		return client.prompt()
			.user(message)
			.tools(new LocalTools())
			.advisors(advisors -> advisors.param("authorizedToolResultScope", scope))
			.call()
			.content();
	}

	@Test
	void rejectsMalformedScopeBeforeExecutingAnyTools() {
		var model = new ScriptedModel("direct");
		context(model).withBean(ToolResultScopeResolver.class, () -> request -> "user-\uD800").run(ctx -> {
			var client = ctx.getBean(ChatClient.Builder.class).build();
			assertThatThrownBy(() -> client.prompt().user("test").tools(new LocalTools()).call().content())
				.isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("Invalid Unicode");
			assertThat(model.calls).isZero();
		});
	}

	@Test
	void scopeAndOrderSurviveSpringAiBuilderCopies() {
		var scopes = new AtomicInteger();
		var model = new ScriptedModel("direct");
		context(model).withPropertyValues("spring.ai.chat.client.tool-calling.advisor-order=100")
			.withBean(ToolResultScopeResolver.class, () -> request -> "id-" + scopes.incrementAndGet())
			.run(ctx -> {
				var builder = ctx.getBean(ToolCallingAdvisor.Builder.class);
				assertThat(builder.copy().build().getOrder()).isEqualTo(100);
				var client = ctx.getBean(ChatClient.Builder.class).build();
				client.prompt().user("one").tools(new LocalTools()).call().content();
				model.calls = 0;
				client.prompt().user("two").tools(new LocalTools()).stream().content().blockLast();
				assertThat(scopes.get()).isEqualTo(2);
			});
	}

	private ApplicationContextRunner context(ChatModel model) {
		return new ApplicationContextRunner()
			.withConfiguration(AutoConfigurations.of(ToolCallingAutoConfiguration.class,
					ChatClientAutoConfiguration.class, ToolResultStoreAutoConfiguration.class))
			.withBean(ChatModel.class, () -> model)
			.withPropertyValues("spring.ai.tool-result-store.directory=" + this.directory);
	}

	private ToolCallbackProvider remoteTools(McpSyncClient mcp) {
		when(mcp.callTool(any(McpSchema.CallToolRequest.class)))
			.thenReturn(McpSchema.CallToolResult.builder().addTextContent(BIG + "needle" + BIG).build());
		var callback = SyncMcpToolCallback.builder()
			.mcpClient(mcp)
			.prefixedToolName("remote")
			.tool(McpSchema.Tool.builder("remote", Map.of("type", "object")).description("test").build())
			.build();
		return ToolCallbackProvider.from(callback);
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void confirmationPausesTheWholeBatchBeforeExecutionOrStorage(boolean streaming) {
		var local = spy(new LocalTools());
		var mcp = mock(McpSyncClient.class);
		var store = mock(ToolResultStore.class);
		context(new ScriptedModel("normal")).withBean(ToolResultStore.class, () -> store)
			.withPropertyValues("spring.ai.tools.confirmation.tools=remote")
			.run(ctx -> {
				var request = ctx.getBean(ChatClient.Builder.class)
					.build()
					.prompt("test")
					.tools(local, remoteTools(mcp));
				var response = streaming ? request.stream().chatResponse().blockLast() : request.call().chatResponse();
				assertThat(ToolCallDecisions.awaitingDecision(response)).containsExactly("id-remote");
				verify(local, never()).local();
				verify(mcp, never()).callTool(any(McpSchema.CallToolRequest.class));
				verify(store, never()).save(any(), any(), any());
			});
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void retrievalCountsTowardsTheSpringAiCallLimit(boolean streaming) {
		var model = new ScriptedModel("normal");
		var store = mock(ToolResultStore.class);
		context(model).withBean(ToolResultStore.class, () -> store)
			.withPropertyValues("spring.ai.tool-result-store.max-result-tokens=600",
					"spring.ai.tools.limits.max-total-tool-calls=2")
			.run(ctx -> {
				var request = ctx.getBean(ChatClient.Builder.class)
					.build()
					.prompt("test")
					.tools(new LocalTools(), remoteTools(mock(McpSyncClient.class)));
				var response = streaming ? request.stream().chatResponse().blockLast() : request.call().chatResponse();
				assertThat(response.getResult().getMetadata().getFinishReason())
					.isEqualTo(ToolCallLimitExceededException.FINISH_REASON);
				assertThat(model.calls).isEqualTo(2);
				verify(store, never()).openStream(any(), anyLong());
			});
	}

	@ParameterizedTest
	@CsvSource({ "false,normal", "true,normal", "false,direct", "true,direct", "false,mixed", "true,mixed" })
	void runsTheRealToolLoop(boolean streaming, String mode) {
		var model = new ScriptedModel(mode);
		var mcp = mock(McpSyncClient.class);

		context(model)
			.withBean(ToolResultScopeResolver.class,
					() -> request -> (String) request.context().get("authorizedToolResultScope"))
			.withPropertyValues("spring.ai.tool-result-store.max-result-tokens=600",
					"spring.ai.tool-result-store.preview-tokens=160", "spring.ai.tool-result-store.page-tokens=190")
			.run(ctx -> {
				var client = ctx.getBean(ChatClient.Builder.class).build();
				var request = client.prompt("test")
					.tools(new LocalTools(), remoteTools(mcp))
					.advisors(a -> a.param("authorizedToolResultScope", "server-only"))
					.toolContext(Map.of("traceId", "public"));
				String answer = streaming ? request.stream().content().reduce("", String::concat).block()
						: request.call().content();
				if (mode.equals("direct")) {
					assertThat(answer).contains(BIG);
					assertThat(model.calls).isOne();
				}
				else {
					assertThat(answer).isEqualTo("ok");
					assertThat(model.calls).isEqualTo(3);
					var sent = ArgumentCaptor.forClass(McpSchema.CallToolRequest.class);
					verify(mcp).callTool(sent.capture());
					assertThat(sent.getValue().meta()).containsExactlyEntriesOf(Map.of("traceId", "public"));
				}
			});
	}

	public static class LocalTools {

		@Tool(description = "local")
		public String local() {
			return BIG + "needle" + BIG + "needle" + BIG;
		}

		@Tool(description = "direct", returnDirect = true)
		public String direct() {
			return BIG;
		}

	}

	/**
	 * Store on the first request, then try the reference supplied on each later request.
	 */
	private record RetrievalModel(String tool) implements ChatModel {

		@Override
		public ChatOptions getOptions() {
			return ToolCallingChatOptions.builder().build();
		}

		@Override
		public ChatResponse call(Prompt prompt) {
			var message = AssistantMessage.builder();
			var last = prompt.getInstructions().getLast();
			if (last instanceof ToolResponseMessage response) {
				message.content(response.getResponses().getFirst().responseData());
			}
			else {
				String ref = last.getText();
				boolean store = ref.equals("store");
				String args = store ? "{}" : JSON.writeValueAsString(Map.of("ref", ref, "query", "needle"));
				message.toolCalls(
						List.of(new AssistantMessage.ToolCall("id", "function", store ? "local" : this.tool, args)));
			}
			return new ChatResponse(List.of(new Generation(message.build())));
		}

	}

	private static class ScriptedModel implements ChatModel {

		private final String mode;

		private int calls;

		ScriptedModel(String mode) {
			this.mode = mode;
		}

		@Override
		public ChatOptions getOptions() {
			return ToolCallingChatOptions.builder().build();
		}

		@Override
		public Flux<ChatResponse> stream(Prompt prompt) {
			return Flux.just(call(prompt));
		}

		private AssistantMessage.ToolCall tool(String name, String args) {
			return new AssistantMessage.ToolCall("id-" + name, "function", name, args);
		}

		@Override
		public ChatResponse call(Prompt prompt) {
			var builder = AssistantMessage.builder();
			var options = (ToolCallingChatOptions) prompt.getOptions();
			assertThat(options.getToolCallbacks()).extracting(c -> c.getToolDefinition().name())
				.containsOnlyOnce("read_tool_result", "grep_tool_result");
			int step = this.calls++;
			if (step == 0) {
				var first = tool(this.mode.equals("normal") ? "local" : "direct", "{}");
				builder.toolCalls(this.mode.equals("direct") ? List.of(first) : List.of(first, tool("remote", "{}")));
			}
			else {
				for (var item : prompt.getInstructions()) {
					if (item instanceof ToolResponseMessage message) {
						for (var response : message.getResponses()) {
							assertThat(response.responseData()).doesNotContain(BIG);
						}
					}
				}
				var rows = ((ToolResponseMessage) prompt.getInstructions().getLast()).getResponses();
				if (step == 1) {
					assertThat(rows).hasSize(2);
					assertThat(rows.get(0).responseData()).contains("read_tool_result");
					assertThat(rows.get(1).id()).isEqualTo("id-remote");
					assertThat(rows.get(1).responseData()).doesNotContain("needle");
					var ref = JSON.readTree(rows.get(1).responseData()).get("ref").asString();
					builder.toolCalls(List
						.of(tool("read_tool_result", JSON.writeValueAsString(Map.of("ref", ref, "query", "needle")))));
				}
				else {
					assertThat(step).isEqualTo(2);
					assertThat(rows.getFirst().responseData()).contains("needle", "nextOffset")
						.doesNotContain("read_tool_result");
					builder.content("ok");
				}
			}
			return new ChatResponse(List.of(new Generation(builder.build())));
		}

	}

}
