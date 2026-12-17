package io.github.mattserra06.ai.toolresult.autoconfigure;

import java.nio.file.Path;
import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.bind.DefaultValue;

import io.github.mattserra06.ai.toolresult.ToolResultLimits;

/**
 * Storage selection, token budgets and expiration settings for the tool loop.
 *
 * @param enabled enable automatic result storage and retrieval
 * @param type select local files or JDBC, preferring JDBC when its module is installed
 * @param maxResultTokens threshold for a single tool response, defaulting to 8192 or the
 * configured batch threshold if smaller
 * @param maxBatchTokens combined threshold for one batch of tool calls, defaulting to the
 * larger of 16384 and maxResultTokens
 * @param previewTokens maximum tokens in a reference and its excerpt, defaulting to 128
 * @param pageTokens maximum tokens returned by each read
 * @param timeToLive retention period from the original write
 * @param cleanupInterval delay between expiration sweeps
 * @param directory private local directory, defaulting to ~/.spring-ai/tool-results
 * @param maxScanChars UTF-16 units to search per literal query, excluding initial seek
 * and lookahead
 */
@ConfigurationProperties(ToolResultStoreProperties.PREFIX)
public record ToolResultStoreProperties(boolean enabled, Type type, int maxResultTokens, Integer maxBatchTokens,
		Integer previewTokens, Integer pageTokens, Duration timeToLive, Duration cleanupInterval, Path directory,
		int maxScanChars) {

	public static final String PREFIX = "spring.ai.tool-result-store";

	// Box the result limit during binding so only an omitted limit adapts to a smaller
	// batch.
	@ConstructorBinding
	ToolResultStoreProperties(@DefaultValue("true") boolean enabled, @DefaultValue("auto") Type type,
			Integer maxResultTokens, Integer maxBatchTokens, Integer previewTokens, Integer pageTokens,
			@DefaultValue("1h") Duration timeToLive, @DefaultValue("10m") Duration cleanupInterval, Path directory,
			@DefaultValue("1048576") int maxScanChars) {
		this(enabled, type, maxResultTokens != null ? maxResultTokens : defaultResultTokens(maxBatchTokens),
				maxBatchTokens, previewTokens, pageTokens, timeToLive, cleanupInterval, directory, maxScanChars);
	}

	private static int defaultResultTokens(Integer maxBatchTokens) {
		return maxBatchTokens == null ? ToolResultLimits.DEFAULT_MAX_RESULT_TOKENS
				: Math.min(ToolResultLimits.DEFAULT_MAX_RESULT_TOKENS, maxBatchTokens);
	}

	/** Derive unset batch and page budgets from the individual ceiling. */
	public ToolResultStoreProperties {
		if (maxBatchTokens == null) {
			maxBatchTokens = Math.max(ToolResultLimits.DEFAULT_MAX_BATCH_TOKENS, maxResultTokens);
		}
		if (previewTokens == null) {
			previewTokens = ToolResultLimits.DEFAULT_PREVIEW_TOKENS;
		}
		if (pageTokens == null) {
			pageTokens = Math.min(2048, maxResultTokens);
		}
	}

	/** Select the built-in store when the application does not provide one. */
	public enum Type {

		/** Prefer JDBC when a single or primary data source is available. */
		AUTO,

		/** Use files in the configured private directory. */
		FILE,

		/** Require JDBC and fail startup if its prerequisites are missing. */
		JDBC

	}

	ToolResultLimits limits() {
		return new ToolResultLimits(this.maxResultTokens, this.maxBatchTokens, this.previewTokens, this.pageTokens,
				this.timeToLive, this.maxScanChars);
	}
}
