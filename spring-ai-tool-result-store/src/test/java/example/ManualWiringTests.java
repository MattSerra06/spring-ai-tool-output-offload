package example;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tokenizer.JTokkitTokenCountEstimator;
import org.springframework.ai.tool.annotation.Tool;

import io.github.mattserra06.ai.toolresult.FileSystemToolResultStore;
import io.github.mattserra06.ai.toolresult.ToolResultAdvisor;
import io.github.mattserra06.ai.toolresult.ToolResultLimits;
import io.github.mattserra06.ai.toolresult.ToolResultProcessor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ManualWiringTests {

	@Test
	@SuppressWarnings("deprecation")
	void missingProcessorCannotSilentlyDisableStorage() {
		assertThatThrownBy(ToolResultAdvisor::builder).isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("ToolResultAdvisor.builder(processor)");
	}

	@Test
	void wiresTheCoreAdvisorWithoutBootAndPreservesStructuredHistory(@TempDir Path directory) {
		var store = new FileSystemToolResultStore(directory);
		var processor = new ToolResultProcessor(store, new JTokkitTokenCountEstimator(), ToolResultLimits.defaults());
		var advisor = ToolResultAdvisor.builder(processor).build();
		ChatClient client = ChatClient.builder(new Model()).defaultAdvisors(advisor).build();

		var part = TextPart.of("previous").withAttributes(Map.of("language", "en"));
		var result = new ToolResultPart("old", "lookup", List.of(part), true, null, Map.of("source", "cache"));
		var history = ToolResponseMessage.builder().metadata(Map.of("turn", 1)).result(result).build();
		String answer = client.prompt()
			.messages(history)
			.user("Fetch the report")
			.tools(new Reports())
			.call()
			.content();

		assertThat(answer).contains("read_tool_result", "ref")
			.doesNotContain(" report".repeat(ToolResultLimits.DEFAULT_MAX_RESULT_TOKENS));
	}

	public static class Reports {

		@Tool(description = "Fetch the report")
		public String report() {
			return " report".repeat(ToolResultLimits.DEFAULT_MAX_RESULT_TOKENS + 1);
		}

	}

	private static class Model implements ChatModel {

		@Override
		public ChatOptions getOptions() {
			return ToolCallingChatOptions.builder().build();
		}

		@Override
		public ChatResponse call(Prompt prompt) {
			var history = (ToolResponseMessage) prompt.getInstructions().getFirst();
			assertThat(history.getMetadata()).containsEntry("turn", 1);
			var result = history.getResults().getFirst();
			assertThat(result.isError()).isTrue();
			assertThat(result.attributes()).containsEntry("source", "cache");
			assertThat(result.content().getFirst().attributes()).containsEntry("language", "en");

			var message = AssistantMessage.builder();
			if (prompt.getInstructions().getLast() instanceof ToolResponseMessage response) {
				message.content(response.getResponses().getFirst().responseData());
			}
			else {
				message.toolCalls(List.of(new AssistantMessage.ToolCall("new", "function", "report", "{}")));
			}
			return new ChatResponse(List.of(new Generation(message.build())));
		}

	}

}
