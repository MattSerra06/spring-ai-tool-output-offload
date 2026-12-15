package io.github.mattserra06.ai.toolresult.autoconfigure;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.ai.chat.client.AdvisorParams;
import org.springframework.ai.chat.client.advisor.ToolCallingAdvisor;
import io.github.mattserra06.ai.toolresult.ToolResultScopeResolver;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import reactor.core.publisher.Flux;
import tools.jackson.databind.json.JsonMapper;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.mcp.SyncMcpToolCallback;
import org.springframework.ai.model.chat.client.autoconfigure.ChatClientAutoConfiguration;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.autoconfigure.ToolCallingAutoConfiguration;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ChatClientIntegrationTests {

	private static final String BIG = " Spring AI".repeat(900);

	@TempDir
	Path directory;

	@Test
	void manualToolDispatchDoesNotExposeAReader() {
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

	@ParameterizedTest
	@CsvSource({ "false,normal", "true,normal", "false,direct", "true,direct", "false,mixed", "true,mixed" })
	void runsTheRealToolLoop(boolean streaming, String mode) {
		var model = new ScriptedModel(mode);
		var mcp = mock(McpSyncClient.class);
		when(mcp.callTool(any(McpSchema.CallToolRequest.class)))
			.thenReturn(McpSchema.CallToolResult.builder().addTextContent(BIG + "needle" + BIG).build());
		var callback = SyncMcpToolCallback.builder()
			.mcpClient(mcp)
			.prefixedToolName("remote")
			.tool(McpSchema.Tool.builder()
				.name("remote")
				.description("test")
				.inputSchema(Map.of("type", "object"))
				.build())
			.build();

		context(model)
			.withPropertyValues("spring.ai.tool-result-store.max-result-tokens=600",
					"spring.ai.tool-result-store.preview-tokens=160", "spring.ai.tool-result-store.page-tokens=190")
			.run(ctx -> {
				var client = ctx.getBean(ChatClient.Builder.class).build();
				var request = client.prompt().user("test").tools(new LocalTools(), ToolCallbackProvider.from(callback));
				String answer = streaming ? request.stream().content().reduce("", String::concat).block()
						: request.call().content();
				if (mode.equals("direct")) {
					assertThat(answer).contains(BIG);
					assertThat(model.calls).isOne();
				}
				else {
					assertThat(answer).isEqualTo("ok");
					assertThat(model.calls).isEqualTo(3);
					verify(mcp, times(1)).callTool(any(McpSchema.CallToolRequest.class));
				}
			});
	}

	public static class LocalTools {

		@Tool(description = "local")
		public String local() {
			return BIG;
		}

		@Tool(description = "direct", returnDirect = true)
		public String direct() {
			return BIG;
		}

	}

	private static class ScriptedModel implements ChatModel {

		private final String mode;

		private final JsonMapper json = new JsonMapper();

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
				.containsOnlyOnce("read_tool_result");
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
					var ref = this.json.readTree(rows.get(1).responseData()).get("ref").asString();
					builder.toolCalls(List.of(tool("read_tool_result",
							this.json.writeValueAsString(Map.of("ref", ref, "query", "needle")))));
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
