package io.github.mattserra06.ai.toolresult;

import java.time.Duration;

import org.springframework.util.Assert;

/**
 * Token budgets, retention period and search limit for tool results.
 * <p>
 * Budgets apply to the estimated token count of the tool text sent to the model,
 * including JSON escaping, references and pagination metadata.
 *
 * @param maxResultTokens maximum tokens for a single inline result, at least 128
 * @param maxBatchTokens maximum tokens for one batch of tool responses, at least
 * {@code maxResultTokens}
 * @param previewTokens maximum tokens for a replacement including its preview, between
 * 128 and {@code maxResultTokens}
 * @param pageTokens maximum tokens for a read or search page, between 128 and
 * {@code maxResultTokens}
 * @param timeToLive lifetime of a stored result from the initial write, at least one
 * millisecond
 * @param maxScanChars positive limit on candidate match positions per literal search, in
 * UTF-16 units, excluding the initial seek, JSON selection and lookahead
 * @see ToolResultProcessor
 */
public record ToolResultLimits(int maxResultTokens, int maxBatchTokens, int previewTokens, int pageTokens,
		Duration timeToLive, int maxScanChars) {

	/** Default maximum estimated tokens in one inline result. */
	public static final int DEFAULT_MAX_RESULT_TOKENS = 8192;

	/** Default combined budget for all results from one assistant message. */
	public static final int DEFAULT_MAX_BATCH_TOKENS = 16384;

	/** Default token budget for a preview including its reference. */
	public static final int DEFAULT_PREVIEW_TOKENS = 128;

	/** Default number of UTF-16 units to search per call. */
	public static final int DEFAULT_MAX_SCAN_CHARS = 1048576;

	/**
	 * Create limits using {@link #DEFAULT_MAX_SCAN_CHARS} for literal searches.
	 * @param maxResultTokens the individual result budget
	 * @param maxBatchTokens the combined budget for one batch
	 * @param previewTokens the preview budget
	 * @param pageTokens the read and search page budget
	 * @param timeToLive the lifetime of a stored result
	 */
	public ToolResultLimits(int maxResultTokens, int maxBatchTokens, int previewTokens, int pageTokens,
			Duration timeToLive) {
		this(maxResultTokens, maxBatchTokens, previewTokens, pageTokens, timeToLive, DEFAULT_MAX_SCAN_CHARS);
	}

	/**
	 * Create limits with a custom search bound.
	 * @param maxResultTokens the individual result budget
	 * @param maxBatchTokens the combined budget for one batch
	 * @param previewTokens the preview budget
	 * @param pageTokens the read and search page budget
	 * @param timeToLive the lifetime of a stored result
	 * @param maxScanChars the search bound in UTF-16 units
	 * @throws IllegalArgumentException if a limit is outside its supported range
	 */
	public ToolResultLimits {
		Assert.isTrue(maxResultTokens >= 128, "max-result-tokens must be at least 128");
		Assert.isTrue(maxBatchTokens >= maxResultTokens, "max-batch-tokens must cover one result");
		Assert.isTrue(previewTokens >= 128 && previewTokens <= maxResultTokens,
				"preview-tokens must be between 128 and max-result-tokens");
		Assert.isTrue(pageTokens >= 128 && pageTokens <= maxResultTokens,
				"page-tokens must be between 128 and max-result-tokens");
		Assert.isTrue(maxScanChars > 0, "max-scan-chars must be positive");
		Assert.isTrue(timeToLive != null && timeToLive.toMillis() > 0, "time-to-live must be at least 1ms");
	}

	/**
	 * Return the default limits for a one-hour lifetime.
	 * @return limits of 8192 tokens per result, 16384 per batch, 128 per preview and 2048
	 * per page, with {@link #DEFAULT_MAX_SCAN_CHARS} for searches
	 */
	public static ToolResultLimits defaults() {
		return new ToolResultLimits(DEFAULT_MAX_RESULT_TOKENS, DEFAULT_MAX_BATCH_TOKENS, DEFAULT_PREVIEW_TOKENS, 2048,
				Duration.ofHours(1));
	}
}
