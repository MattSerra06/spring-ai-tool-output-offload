package io.github.mattserra06.ai.toolresult;

import java.time.Clock;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

import io.micrometer.core.instrument.MeterRegistry;
import org.jspecify.annotations.Nullable;

import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.part.MessagePart;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolExecutionResult;
import org.springframework.ai.tokenizer.TokenCountEstimator;
import org.springframework.util.Assert;

/**
 * Applies per-result and batch token limits to the latest Spring AI tool response.
 * <p>
 * First reserve compact references for oversized results. If the batch still exceeds its
 * budget, prioritize reducing repeatable retrieval pages before storing smaller action
 * results. Only a feasible plan may write to the store. The remaining budget is shared
 * among previews, leaving earlier history unchanged.
 * <p>
 * Reuse one processor across requests. The advisor creates a separate reader and access
 * scope for each request.
 *
 * @see ToolResultAdvisor#builder(ToolResultProcessor)
 * @see ToolResultLimits
 */
public final class ToolResultProcessor {

	private static final Log logger = LogFactory.getLog(ToolResultProcessor.class);

	private final ToolResultStore store;

	private final ToolResultText text;

	private final ToolResultLimits limits;

	private final Clock clock;

	private final @Nullable ToolResultMetrics metrics;

	/**
	 * Create a processor using the system UTC clock.
	 * @param store storage shared by requests
	 * @param estimator token estimator for model-visible text
	 * @param limits budgets and retention policy
	 */
	public ToolResultProcessor(ToolResultStore store, TokenCountEstimator estimator, ToolResultLimits limits) {
		this(store, estimator, limits, Clock.systemUTC());
	}

	/**
	 * Create a processor with an explicit clock for result expiration.
	 * @param store storage shared by requests
	 * @param estimator token estimator for model-visible text
	 * @param limits budgets and retention policy
	 * @param clock clock used to compute expiry timestamps
	 */
	public ToolResultProcessor(ToolResultStore store, TokenCountEstimator estimator, ToolResultLimits limits,
			Clock clock) {
		this(store, estimator, limits, clock, null);
	}

	/**
	 * Create a processor with optional Micrometer instrumentation. Metrics exclude tool
	 * names, references, scopes, queries and content.
	 * @param store storage shared by requests
	 * @param estimator token estimator for model-visible text
	 * @param limits budgets and retention policy
	 * @param clock clock used to compute expiry timestamps
	 * @param registry meter registry, or {@code null} to disable recording
	 */
	public ToolResultProcessor(ToolResultStore store, TokenCountEstimator estimator, ToolResultLimits limits,
			Clock clock, @Nullable MeterRegistry registry) {
		Assert.notNull(store, "A ToolResultStore is required");
		Assert.notNull(estimator, "A TokenCountEstimator is required");
		Assert.notNull(limits, "ToolResultLimits are required");
		Assert.notNull(clock, "A clock is required");
		this.store = store;
		this.text = new ToolResultText(estimator);
		this.limits = limits;
		this.clock = clock;
		this.metrics = ToolResultMetrics.create(registry);
	}

	ReadToolResultCallback reader(String scope) {
		return new ReadToolResultCallback(scope, this.store, this.text, this.limits.pageTokens(),
				this.limits.maxScanChars(), this.metrics);
	}

	GrepToolResultCallback grep(ReadToolResultCallback reader) {
		return new GrepToolResultCallback(reader);
	}

	ToolExecutionResult process(Prompt prompt, ToolExecutionResult result) {
		var history = result.conversationHistory();
		if (result.returnDirect() || history.isEmpty() || !(history.getLast() instanceof ToolResponseMessage batch)
				|| !(prompt.getOptions() instanceof ToolCallingChatOptions options)
				|| options.getToolCallbacks() == null) {
			return result;
		}
		var reader = options.getToolCallbacks()
			.stream()
			.filter(ReadToolResultCallback.class::isInstance)
			.map(ReadToolResultCallback.class::cast)
			.findFirst()
			.orElse(null);
		if (reader == null) {
			return result;
		}
		var parts = batch.getParts();
		var measured = measureBatch(parts, reader);
		long total = measured.tokens();
		if (measured.required().isEmpty() && !measured.oversizedPage() && total <= this.limits.maxBatchTokens()) {
			return result;
		}

		// Make room for mandatory references first. Reduce repeatable pages before
		// risking the loss of an action result if storage fails.
		var updated = new ArrayList<>(parts);
		var replacements = new ArrayList<Replacement>();
		total = reserveReferences(measured.required(), replacements, total);
		total = reducePages(measured.pages(), updated, total);
		if (total > this.limits.maxBatchTokens()) {
			total = reserveReferences(measured.optional(), replacements, total);
		}
		if (total > this.limits.maxBatchTokens()) {
			throw new IllegalStateException("Tool batch exceeds max-batch-tokens even after reduction. "
					+ "Tools have already run. Increase the budget or reduce parallel calls.");
		}
		int spare = storeResults(reader, replacements, (int) (this.limits.maxBatchTokens() - total));
		applyPreviews(replacements, updated, spare);
		var messages = new ArrayList<>(history);
		messages.set(messages.size() - 1,
				ToolResponseMessage.builder().parts(updated).metadata(batch.getMetadata()).build());
		return ToolExecutionResult.builder().conversationHistory(messages).returnDirect(false).build();
	}

	// Only single text parts participate in budgeting. Keep their original indexes
	// so that prioritizing larger results never changes the order seen by the model.
	private MeasuredBatch measureBatch(List<MessagePart> parts, ReadToolResultCallback reader) {
		var required = new ArrayList<Candidate>();
		var candidates = new ArrayList<Candidate>();
		var pages = new ArrayList<Candidate>();
		long total = 0;
		boolean oversizedPage = false;
		Candidate previous = null;
		for (int i = 0; i < parts.size(); i++) {
			if (parts.get(i) instanceof ToolResultPart part && part.content().size() == 1
					&& part.content().getFirst() instanceof TextPart value) {
				boolean page = ReadToolResultCallback.NAME.equals(part.name())
						|| GrepToolResultCallback.NAME.equals(part.name());
				// A partial count always triggers replacement. Its contribution
				// is removed before allocating the remaining batch budget.
				ToolResultTokenCounter.Estimate estimate;
				if (page) {
					estimate = reader.estimatePage(value.text(), this.text);
				}
				else if (previous != null
						&& this.text.canReuse(previous.estimate(), previous.value().text(), value.text())) {
					estimate = previous.estimate();
				}
				else {
					estimate = this.text.estimate(value.text(), this.limits.maxResultTokens());
				}
				var item = new Candidate(i, part, value, estimate);
				total += item.tokens();
				if (page) {
					oversizedPage |= item.tokens() > this.limits.pageTokens();
					pages.add(item);
					continue;
				}
				// Reuse only the estimate, never a stored result or a retrieval page.
				previous = item;
				if (item.tokens() > this.limits.maxResultTokens()) {
					required.add(item);
				}
				else {
					candidates.add(item);
				}
			}
		}
		return new MeasuredBatch(total, oversizedPage, required, candidates, pages);
	}

	// Reserve the smallest useful response first. A full preview can be larger
	// than a result that only needs replacing because of the batch limit.
	private long reserveReferences(List<Candidate> candidates, List<Replacement> replacements, long total) {
		candidates.sort(Comparator.comparingInt(Candidate::tokens).reversed());
		for (Candidate item : candidates) {
			if (item.tokens() <= this.limits.maxResultTokens() && total <= this.limits.maxBatchTokens()) {
				break;
			}
			UUID ref = UUID.randomUUID();
			var compact = this.text.measure(ToolResultText.reference(ref));
			if (compact.tokens() >= item.tokens() || compact.tokens() > this.limits.previewTokens()) {
				if (item.tokens() > this.limits.maxResultTokens()) {
					throw new IllegalStateException("Tool reference exceeds preview-tokens. Tools have already run.");
				}
				continue;
			}
			replacements.add(new Replacement(item, ref, compact));
			total += compact.tokens() - item.tokens();
		}
		return total;
	}

	// Defer writes until the entire batch can fit. A failed write must never expose
	// a reference to content that was not saved.
	private int storeResults(ReadToolResultCallback reader, List<Replacement> replacements, int spare) {
		var iterator = replacements.listIterator();
		while (iterator.hasNext()) {
			Replacement replacement = iterator.next();
			Candidate item = replacement.item();
			// A shorter failure notice can free enough space to keep a later result.
			int extra = item.tokens() - replacement.compact().tokens();
			if (item.tokens() <= this.limits.maxResultTokens() && extra <= spare) {
				spare -= extra;
				iterator.remove();
				continue;
			}
			String content = item.value().text();
			var key = reader.key(replacement.ref());
			try {
				save(key, content);
				reader.rememberLength(key, content.length());
			}
			catch (RuntimeException ex) {
				logger.warn("Tool result storage unavailable (" + ex.getClass().getSimpleName()
						+ "); returning a bounded preview");
				var notice = this.text.measure(ToolResultText.UNAVAILABLE);
				spare += replacement.compact().tokens() - notice.tokens();
				if (notice.tokens() > this.limits.previewTokens() || spare < 0) {
					throw new IllegalStateException(
							"Tool failure notice exceeds the token budget. Tools have already run.");
				}
				iterator.set(new Replacement(item, null, notice));
			}
		}
		return spare;
	}

	private void save(ToolResultKey key, String content) {
		var expiresAt = this.clock.instant().plus(this.limits.timeToLive());
		if (this.metrics == null) {
			this.store.save(key, content, expiresAt);
			return;
		}
		long start = System.nanoTime();
		boolean saved = false;
		try {
			this.store.save(key, content, expiresAt);
			saved = true;
		}
		finally {
			this.metrics.recordSave(start, content.length(), saved);
		}
	}

	// Never store pages from the reader or search tool.
	private long reducePages(List<Candidate> pages, List<MessagePart> parts, long total) {
		if (pages.isEmpty()) {
			return total;
		}
		pages.sort(Comparator.comparingInt(Candidate::tokens).reversed());
		var retry = this.text.measure(ToolResultText.error("Read fewer pages in parallel"));
		for (Candidate page : pages) {
			if (page.tokens() <= this.limits.pageTokens() && total <= this.limits.maxBatchTokens()) {
				break;
			}
			if (retry.tokens() > this.limits.pageTokens()) {
				throw new IllegalStateException("Read error exceeds page-tokens. Tools have already run.");
			}
			if (retry.tokens() < page.tokens()) {
				parts.set(page.index(), page.replace(retry.value()));
				total += retry.tokens() - page.tokens();
			}
		}
		return total;
	}

	// Share spare tokens among previews, passing unused space to later entries.
	private void applyPreviews(List<Replacement> replacements, List<MessagePart> parts, int spare) {
		int remaining = replacements.size();
		for (Replacement replacement : replacements) {
			Candidate item = replacement.item();
			int budget = Math.min(this.limits.previewTokens(), replacement.compact().tokens() + spare / remaining);
			var preview = this.text.preview(item.value().text(), item.estimate(), replacement.ref(),
					Math.min(budget, item.tokens() - 1), replacement.compact());
			if (this.metrics != null && replacement.ref() != null) {
				// Reuse the windowed estimate even when only a prefix was counted.
				this.metrics.recordReduction(item.tokens() - preview.tokens());
			}
			parts.set(item.index(), item.replace(preview.value()));
			spare -= preview.tokens() - replacement.compact().tokens();
			remaining--;
		}
	}

	private record MeasuredBatch(long tokens, boolean oversizedPage, List<Candidate> required, List<Candidate> optional,
			List<Candidate> pages) {
	}

	private record Replacement(Candidate item, @Nullable UUID ref, ToolResultText.Measured compact) {
	}

	private record Candidate(int index, ToolResultPart part, TextPart value, ToolResultTokenCounter.Estimate estimate) {

		int tokens() {
			return this.estimate.tokens();
		}

		MessagePart replace(String text) {
			var replacement = new TextPart(text, this.value.payload(), this.value.attributes());
			return new ToolResultPart(this.part.id(), this.part.name(), List.of(replacement), this.part.isError(),
					this.part.payload(), this.part.attributes());
		}
	}

}
