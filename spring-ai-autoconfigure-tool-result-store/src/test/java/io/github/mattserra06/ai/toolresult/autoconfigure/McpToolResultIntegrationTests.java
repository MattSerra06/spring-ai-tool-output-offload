package io.github.mattserra06.ai.toolresult.autoconfigure;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.transport.ServerParameters;
import io.modelcontextprotocol.client.transport.StdioClientTransport;
import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.transport.StdioServerTransportProvider;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.mcp.McpToolNamePrefixGenerator;
import org.springframework.ai.mcp.SyncMcpToolCallbackProvider;
import org.springframework.ai.model.chat.client.autoconfigure.ChatClientAutoConfiguration;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.autoconfigure.ToolCallingAutoConfiguration;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

class McpToolResultIntegrationTests {

	@Test
	void searchesAndReadsTheSecondMatchFromAnMcpTool(@TempDir Path directory) {
		var server = ServerParameters.builder(Path.of(System.getProperty("java.home"), "bin", "java").toString())
			.args("-cp", System.getProperty("java.class.path"), McpToolResultIntegrationTests.class.getName())
			.build();
		var transport = new StdioClientTransport(server, McpJsonDefaults.getMapper());
		var client = McpClient.sync(transport).build();
		try {
			client.initialize();
			var tools = SyncMcpToolCallbackProvider.builder()
				.mcpClients(client)
				.toolNamePrefixGenerator(McpToolNamePrefixGenerator.noPrefix())
				.build();
			assertLookup(directory, tools);
		}
		finally {
			client.closeGracefully();
		}
	}

	@Test
	void searchesAndReadsTheSecondMatchFromAJavaTool(@TempDir Path directory) {
		assertLookup(directory, new Orders());
	}

	private void assertLookup(Path directory, Object tools) {
		new ApplicationContextRunner()
			.withConfiguration(AutoConfigurations.of(ToolCallingAutoConfiguration.class,
					ChatClientAutoConfiguration.class, ToolResultStoreAutoConfiguration.class))
			.withBean(ChatModel.class, ScriptedModel::new)
			.withPropertyValues("spring.ai.tool-result-store.directory=" + directory,
					"spring.ai.tool-result-store.max-result-tokens=512")
			.run(ctx -> {
				var answer = ctx.getBean(ChatClient.Builder.class)
					.build()
					.prompt()
					.user("Find the latest status of order 42")
					.tools(tools)
					.call()
					.content();
				assertThat(answer).isEqualTo("delivered");
			});
	}

	public static class Orders {

		@Tool(description = "List order events")
		public String orders() {
			var padding = " déjà livré 📦 ".repeat(500);
			return padding + "order 42 pending" + padding + "\nparcel A\norder 42 dispatched\ntrace 27\n"
					+ "in transit ".repeat(20) + "status=delivered" + padding;
		}

	}

	// Runs in the child JVM. Reserve stdout exclusively for MCP JSON-RPC messages.
	public static void main(String[] args) {
		var stdout = System.out;
		System.setOut(System.err);
		var transport = new StdioServerTransportProvider(McpJsonDefaults.getMapper(), System.in, stdout);
		var tool = McpSchema.Tool.builder("orders", Map.of("type", "object")).description("List order events").build();
		String history = new Orders().orders();
		McpServer.sync(transport)
			.toolCall(tool, (exchange, request) -> McpSchema.CallToolResult.builder().addTextContent(history).build())
			.build();
	}

	private static class ScriptedModel implements ChatModel {

		private final JsonMapper json = new JsonMapper();

		private String ref;

		private int offset = -1;

		@Override
		public ChatOptions getOptions() {
			return ToolCallingChatOptions.builder().build();
		}

		@Override
		public ChatResponse call(Prompt prompt) {
			var options = (ToolCallingChatOptions) prompt.getOptions();
			assertThat(options.getToolCallbacks()).extracting(c -> c.getToolDefinition().name())
				.containsExactlyInAnyOrder("orders", "grep_tool_result", "read_tool_result");
			if (!(prompt.getInstructions().getLast() instanceof ToolResponseMessage message)) {
				return invoke("orders", Map.of());
			}
			var row = message.getResponses().getFirst();
			var result = this.json.readTree(row.responseData());
			return switch (row.name()) {
				case "orders" -> {
					assertThat(row.responseData()).doesNotContain("order 42");
					this.ref = result.get("ref").asString();
					yield invoke("grep_tool_result", Map.of("ref", this.ref, "query", "order 42"));
				}
				case "grep_tool_result" -> {
					var matches = result.get("matches");
					if (this.offset < 0) {
						assertThat(matches.size()).isEqualTo(2);
						assertThat(matches.get(1).get("content").asString()).startsWith("order 42")
							.doesNotContain("delivered");
						this.offset = matches.get(1).get("offset").asInt();
						yield invoke("grep_tool_result", Map.of("ref", this.ref, "query", "order 42", "offset",
								this.offset, "before", 1, "after", 1));
					}
					assertThat(matches.size()).isOne();
					var hit = matches.get(0);
					String content = hit.get("content").asString();
					assertThat(content).isIn("parcel A\norder 42 dispatched\ntrace 27",
							"parcel A\\norder 42 dispatched\\ntrace 27");
					assertThat(hit.get("offset").asInt()).isEqualTo(this.offset);
					assertThat(hit.get("contentOffset").asInt()).isEqualTo(this.offset - content.indexOf("order 42"));
					yield invoke("read_tool_result", Map.of("ref", this.ref, "offset", this.offset));
				}
				case "read_tool_result" -> {
					assertThat(result.get("offset").asInt()).isEqualTo(this.offset);
					var page = result.get("content").asString();
					assertThat(page).startsWith("order 42").contains("status=");
					String status = page.split("status=")[1].split(" ")[0];
					yield new ChatResponse(List.of(new Generation(AssistantMessage.builder().content(status).build())));
				}
				default -> throw new AssertionError(row.name());
			};
		}

		private ChatResponse invoke(String name, Map<String, Object> arguments) {
			var call = new AssistantMessage.ToolCall("id-" + name + "-" + this.offset, "function", name,
					this.json.writeValueAsString(arguments));
			return new ChatResponse(
					List.of(new Generation(AssistantMessage.builder().toolCalls(List.of(call)).build())));
		}

	}

}
