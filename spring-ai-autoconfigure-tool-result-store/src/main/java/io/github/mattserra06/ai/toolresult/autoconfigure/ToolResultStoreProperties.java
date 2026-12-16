package io.github.mattserra06.ai.toolresult.autoconfigure;

import java.nio.file.Path;
import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import io.github.mattserra06.ai.toolresult.ToolResultLimits;

/**
 * @param enabled enable automatic result storage and retrieval
 * @param type select local files or JDBC, preferring JDBC when its module is installed
 * @param maxResultTokens threshold for a single tool response
 * @param maxBatchTokens combined threshold for a model's batch of tool calls
 * @param previewTokens maximum tokens in a reference and its excerpt, defaulting to 128
 * @param pageTokens maximum tokens returned by each read
 * @param timeToLive retention period from the original write
 * @param cleanupInterval delay between expiration sweeps
 * @param directory private local directory, defaulting to ~/.spring-ai/tool-results
 * @param maxScanChars UTF-16 units to search per literal query, excluding initial seek
 * and lookahead
 */
@ConfigurationProperties(ToolResultStoreProperties.PREFIX)
public record ToolResultStoreProperties(@DefaultValue("true") boolean enabled, @DefaultValue("auto") Type type,
		@DefaultValue("4096") int maxResultTokens, Integer maxBatchTokens, Integer previewTokens, Integer pageTokens,
		@DefaultValue("1h") Duration timeToLive, @DefaultValue("10m") Duration cleanupInterval, Path directory,
		@DefaultValue("1048576") int maxScanChars) {

	public static final String PREFIX = "spring.ai.tool-result-store";

	public ToolResultStoreProperties {
		if (maxBatchTokens == null) {
			maxBatchTokens = Math.max(8192, maxResultTokens);
		}
		if (previewTokens == null) {
			previewTokens = ToolResultLimits.DEFAULT_PREVIEW_TOKENS;
		}
		if (pageTokens == null) {
			pageTokens = Math.min(2048, maxResultTokens);
		}
	}

	public enum Type {

		AUTO, FILE, JDBC

	}

	ToolResultLimits limits() {
		return new ToolResultLimits(this.maxResultTokens, this.maxBatchTokens, this.previewTokens, this.pageTokens,
				this.timeToLive, this.maxScanChars);
	}
}
