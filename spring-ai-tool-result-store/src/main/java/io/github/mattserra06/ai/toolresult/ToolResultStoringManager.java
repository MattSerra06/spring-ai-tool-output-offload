package io.github.mattserra06.ai.toolresult;

import java.util.List;

import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallDecisions;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.model.tool.ToolExecutionResult;
import org.springframework.ai.tool.definition.ToolDefinition;

/**
 * Keeps Spring AI in charge of execution, confirmations, call limits and direct returns.
 */
final class ToolResultStoringManager implements ToolCallingManager {

	private final ToolCallingManager delegate;

	private final ToolResultProcessor processor;

	ToolResultStoringManager(ToolCallingManager delegate, ToolResultProcessor processor) {
		this.delegate = delegate;
		this.processor = processor;
	}

	@Override
	public List<ToolDefinition> resolveToolDefinitions(ToolCallingChatOptions options) {
		return this.delegate.resolveToolDefinitions(options);
	}

	@Override
	public ToolExecutionResult executeToolCalls(Prompt prompt, ChatResponse response) {
		return this.processor.process(prompt, this.delegate.executeToolCalls(prompt, response));
	}

	@Override
	public ToolExecutionResult executeToolCalls(Prompt prompt, ChatResponse response, ToolCallDecisions decisions) {
		return this.processor.process(prompt, this.delegate.executeToolCalls(prompt, response, decisions));
	}

}
