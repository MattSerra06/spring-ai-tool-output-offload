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
 * A Spring AI tool loop that offers scoped access to stored results.
 * <p>
 * Register the builder with a {@link ToolResultProcessor} to keep large tool responses
 * out of subsequent model calls. Each call or stream subscription gets its own retrieval
 * callbacks. Only the manager inside this loop is decorated.
 *
 * @see ToolResultScopeResolver
 * @see ToolResultStore
 */
public final class ToolResultAdvisor extends ToolCallingAdvisor {

	private final ToolResultProcessor processor;

	private final ToolResultScopeResolver scopeResolver;

	private ToolResultAdvisor(ToolCallingManager manager, ToolExecutionEligibilityChecker checker, int order,
			boolean conversationHistoryEnabled, ToolResultProcessor processor, ToolResultScopeResolver scopeResolver) {
		super(new ToolResultStoringManager(manager, processor), checker, order, conversationHistoryEnabled);
		this.processor = processor;
		this.scopeResolver = scopeResolver;
	}

	/**
	 * Keep the inherited return type so previously compiled clients also fail fast.
	 * @return never returns normally
	 * @throws IllegalStateException always, because storage requires a processor
	 * @deprecated Use {@link #builder(ToolResultProcessor)} to enable result storage.
	 */
	@Deprecated
	public static ToolCallingAdvisor.Builder<?> builder() {
		throw new IllegalStateException(
				"ToolResultAdvisor requires a processor. Use ToolResultAdvisor.builder(processor)");
	}

	/**
	 * Create a builder that uses a fresh access scope for each request by default.
	 * @param processor the processor that measures and stores tool results
	 * @return a builder supporting Spring AI tool loop configuration
	 */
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
	// callbacks before entering its loop. Never reuse a reader from another request.
	private ChatClientRequest prepare(ChatClientRequest request) {
		if (!(request.prompt().getOptions() instanceof ToolCallingChatOptions options)) {
			return request;
		}
		var callbacks = options.getToolCallbacks();
		if (CollectionUtils.isEmpty(callbacks)) {
			return request;
		}
		var tools = new ArrayList<>(callbacks);
		tools.removeIf(tool -> tool instanceof ReadToolResultCallback || tool instanceof GrepToolResultCallback);
		for (var callback : tools) {
			String name = callback.getToolDefinition().name();
			Assert.state(!ReadToolResultCallback.NAME.equals(name) && !GrepToolResultCallback.NAME.equals(name),
					() -> "Tool name " + name + " is reserved by Spring AI Tool Result Store");
		}
		String scope = this.scopeResolver.resolve(request);
		ToolResultKey.checkScope(scope);
		var reader = this.processor.reader(scope);
		tools.add(reader);
		tools.add(this.processor.grep(reader));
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

		/**
		 * Select a server-controlled scope for each request. Use this for sharing
		 * references across authorized turns in the same conversation.
		 * @param scopeResolver strategy for deriving the scope
		 * @return this builder
		 */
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
