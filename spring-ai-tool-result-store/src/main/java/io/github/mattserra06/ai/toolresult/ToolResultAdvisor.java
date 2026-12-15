package io.github.mattserra06.ai.toolresult;

import java.util.ArrayList;
import java.util.UUID;

import reactor.core.publisher.Flux;

import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.ToolCallingAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisorChain;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.model.tool.ToolExecutionEligibilityChecker;
import org.springframework.util.Assert;
import org.springframework.util.CollectionUtils;

/**
 * Spring AI's tool loop with a request-scoped reader. Only the manager used inside this
 * loop is decorated. Explicit tool advisors and manual execution stay independent.
 */
public final class ToolResultAdvisor extends ToolCallingAdvisor {

	private final ToolResultProcessor processor;

	private final ToolResultScopeResolver scopeResolver;

	private ToolResultAdvisor(ToolCallingManager manager, ToolExecutionEligibilityChecker checker, int order,
			boolean history, ToolResultProcessor processor, ToolResultScopeResolver scopeResolver) {
		super(new ToolResultStoringManager(manager, processor), checker, order, history);
		this.processor = processor;
		this.scopeResolver = scopeResolver;
	}

	public static Builder builder(ToolResultProcessor processor) {
		return new Builder(processor);
	}

	@Override
	public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
		return super.adviseCall(prepare(request), chain);
	}

	@Override
	public Flux<ChatClientResponse> adviseStream(ChatClientRequest request, StreamAdvisorChain chain) {
		return Flux.defer(() -> super.adviseStream(prepare(request), chain));
	}

	// ToolCallingAdvisor captures options before doInitializeLoop, so install the
	// callback before entering its loop. Never reuse a reader from another request.
	private ChatClientRequest prepare(ChatClientRequest request) {
		if (!(request.prompt().getOptions() instanceof ToolCallingChatOptions options)) {
			return request;
		}
		var callbacks = options.getToolCallbacks();
		if (CollectionUtils.isEmpty(callbacks)) {
			return request;
		}
		var tools = new ArrayList<>(callbacks);
		tools.removeIf(ReadToolResultCallback.class::isInstance);
		for (var callback : tools) {
			Assert.state(!ReadToolResultCallback.NAME.equals(callback.getToolDefinition().name()),
					"Tool name read_tool_result is reserved by Spring AI Tool Result Store");
		}
		String scope = this.scopeResolver.resolve(request);
		Assert.hasText(scope, "ToolResultScopeResolver must return a non-empty scope");
		tools.add(this.processor.reader(scope));
		var updated = options.mutate().toolCallbacks(tools).build();
		// Prompt.mutate() rebuilds prior tool results from the legacy text view.
		return ChatClientRequest.builder()
			.prompt(new Prompt(request.prompt().getInstructions(), updated))
			.context(request.context())
			.build();
	}

	/** Spring AI copies this builder per request to configure conversation history. */
	public static final class Builder extends ToolCallingAdvisor.Builder<Builder> {

		private final ToolResultProcessor processor;

		private ToolResultScopeResolver scopeResolver = request -> UUID.randomUUID().toString();

		private Builder(ToolResultProcessor processor) {
			Assert.notNull(processor, "A ToolResultProcessor is required");
			this.processor = processor;
		}

		public Builder scopeResolver(ToolResultScopeResolver scopeResolver) {
			Assert.notNull(scopeResolver, "A ToolResultScopeResolver is required");
			this.scopeResolver = scopeResolver;
			return this;
		}

		@Override
		protected Builder newCopy() {
			return new Builder(this.processor).scopeResolver(this.scopeResolver);
		}

		@Override
		public ToolResultAdvisor build() {
			return new ToolResultAdvisor(getToolCallingManager(), getToolExecutionEligibilityChecker(),
					getAdvisorOrder(), isConversationHistoryEnabled(), this.processor, this.scopeResolver);
		}

	}

}
