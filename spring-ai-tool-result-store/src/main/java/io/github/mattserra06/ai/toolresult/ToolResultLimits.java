package io.github.mattserra06.ai.toolresult;

import java.time.Duration;

import org.springframework.util.Assert;

/** All budgets apply to the model-visible text, including JSON wrappers. */
public record ToolResultLimits(int maxResultTokens, int maxBatchTokens, int previewTokens, int pageTokens,
		Duration timeToLive, int maxScanChars) {

	public static final int DEFAULT_PREVIEW_TOKENS = 128;

	public static final int DEFAULT_MAX_SCAN_CHARS = 1048576;

	public ToolResultLimits(int maxResultTokens, int maxBatchTokens, int previewTokens, int pageTokens,
			Duration timeToLive) {
		this(maxResultTokens, maxBatchTokens, previewTokens, pageTokens, timeToLive, DEFAULT_MAX_SCAN_CHARS);
	}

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

	public static ToolResultLimits defaults() {
		return new ToolResultLimits(4096, 8192, DEFAULT_PREVIEW_TOKENS, 2048, Duration.ofHours(1));
	}
}
