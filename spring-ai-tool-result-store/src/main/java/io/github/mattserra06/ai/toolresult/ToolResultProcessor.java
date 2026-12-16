package io.github.mattserra06.ai.toolresult;

import java.time.Clock;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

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
 * Rewrites only the newly completed batch. Earlier history can contain references from
 * previous turns.
 */
public final class ToolResultProcessor {

	private static final Log logger = LogFactory.getLog(ToolResultProcessor.class);

	private final ToolResultStore store;

	private final ToolResultText text;

	private final ToolResultLimits limits;

	private final Clock clock;

	public ToolResultProcessor(ToolResultStore store, TokenCountEstimator estimator, ToolResultLimits limits) {
		this(store, estimator, limits, Clock.systemUTC());
	}

	public ToolResultProcessor(ToolResultStore store, TokenCountEstimator estimator, ToolResultLimits limits,
			Clock clock) {
		Assert.notNull(store, "A ToolResultStore is required");
		Assert.notNull(estimator, "A TokenCountEstimator is required");
		Assert.notNull(limits, "ToolResultLimits are required");
		Assert.notNull(clock, "A clock is required");
		this.store = store;
		this.text = new ToolResultText(estimator);
		this.limits = limits;
		this.clock = clock;
	}

	ReadToolResultCallback reader(String scope) {
		return new ReadToolResultCallback(scope, this.store, this.text, this.limits.pageTokens(),
				this.limits.maxScanChars());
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
		var required = new ArrayList<Candidate>();
		var candidates = new ArrayList<Candidate>();
		var pages = new ArrayList<Candidate>();
		long total = 0;
		boolean oversizedPage = false;
		for (int i = 0; i < parts.size(); i++) {
			if (parts.get(i) instanceof ToolResultPart part && part.content().size() == 1
					&& part.content().getFirst() instanceof TextPart value) {
				boolean page = ReadToolResultCallback.NAME.equals(part.name())
						|| GrepToolResultCallback.NAME.equals(part.name());
				// A partial count always triggers replacement. Its contribution
				// is removed before allocating the remaining batch budget.
				var estimate = page ? reader.estimatePage(value.text(), this.text)
						: this.text.estimate(value.text(), this.limits.maxResultTokens());
				var item = new Candidate(i, part, value, estimate);
				total += item.tokens();
				if (page) {
					oversizedPage |= item.tokens() > this.limits.pageTokens();
					pages.add(item);
				}
				else if (item.tokens() > this.limits.maxResultTokens()) {
					required.add(item);
				}
				else {
					candidates.add(item);
				}
			}
		}
		if (required.isEmpty() && !oversizedPage && total <= this.limits.maxBatchTokens()) {
			return result;
		}
		var updated = new ArrayList<>(parts);
		var replacements = new ArrayList<Replacement>();
		// Once mandatory references are accounted for, retry repeatable reads before
		// risking the loss of an action result if storage fails.
		total = reduceResults(required, reader, replacements, total);
		total = reducePages(pages, updated, total);
		if (total > this.limits.maxBatchTokens()) {
			total = reduceResults(candidates, reader, replacements, total);
		}
		if (total > this.limits.maxBatchTokens()) {
			throw new IllegalStateException("Tool batch exceeds max-batch-tokens even after reduction. "
					+ "Tools have already run. Increase the budget or reduce parallel calls.");
		}
		applyPreviews(replacements, updated, (int) (this.limits.maxBatchTokens() - total));
		var messages = new ArrayList<>(history);
		messages.set(messages.size() - 1,
				ToolResponseMessage.builder().parts(updated).metadata(batch.getMetadata()).build());
		return ToolExecutionResult.builder().conversationHistory(messages).returnDirect(false).build();
	}

	// Reserve the smallest useful response first. A full preview can be larger
	// than a result that only needs replacing because of the batch limit.
	private long reduceResults(List<Candidate> candidates, ReadToolResultCallback reader,
			List<Replacement> replacements, long total) {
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
			try {
				this.store.save(reader.key(ref), item.value().text(),
						this.clock.instant().plus(this.limits.timeToLive()));
			}
			catch (RuntimeException ex) {
				logger.warn("Tool result storage unavailable (" + ex.getClass().getSimpleName()
						+ "); returning a bounded preview");
				ref = null;
				compact = this.text.measure(ToolResultText.UNAVAILABLE);
				if (compact.tokens() > this.limits.previewTokens()) {
					throw new IllegalStateException(
							"Tool failure notice exceeds preview-tokens. Tools have already run.");
				}
			}
			replacements.add(new Replacement(item, ref, compact));
			total += compact.tokens() - item.tokens();
		}
		return total;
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
			parts.set(item.index(), item.replace(preview.value()));
			spare -= preview.tokens() - replacement.compact().tokens();
			remaining--;
		}
	}

	private record Replacement(Candidate item, UUID ref, ToolResultText.Measured compact) {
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
