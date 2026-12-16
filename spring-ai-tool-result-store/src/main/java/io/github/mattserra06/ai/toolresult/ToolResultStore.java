package io.github.mattserra06.ai.toolresult;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Arrays;
import java.util.Optional;

/**
 * Stores the original text sent by a tool. Expired entries must be invisible even before
 * cleanup.
 */
public interface ToolResultStore {

	void save(ToolResultKey key, String content, Instant expiresAt);

	Optional<String> find(ToolResultKey key);

	/**
	 * Open the raw UTF-8 bytes starting at a zero-based byte offset. The caller must
	 * close the stream. At or beyond EOF return a present empty stream. Return an empty
	 * Optional only for a missing or expired result. Override this for bounded-memory
	 * scans, as the default implementation loads the entire result once.
	 */
	default Optional<InputStream> openStream(ToolResultKey key, long byteOffset) {
		checkRange(byteOffset, 0);
		return find(key).map(value -> {
			byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
			int start = (int) Math.min(byteOffset, bytes.length);
			return new ByteArrayInputStream(bytes, start, bytes.length - start);
		});
	}

	/**
	 * Read exactly length bytes or all remaining bytes if fewer are available. At or
	 * beyond EOF return a present empty array. Offset is zero-based in UTF-8.
	 * Implementations can override this to avoid loading the entire result for each page.
	 * Return an empty Optional only for a missing or expired result.
	 */
	default Optional<byte[]> read(ToolResultKey key, long offset, int length) {
		checkRange(offset, length);
		return find(key).map(value -> {
			byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
			int start = (int) Math.min(offset, bytes.length);
			return Arrays.copyOfRange(bytes, start, start + Math.min(length, bytes.length - start));
		});
	}

	static void checkRange(long offset, int length) {
		if (offset < 0 || offset > Long.MAX_VALUE - Long.BYTES || length < 0) {
			throw new IllegalArgumentException("Invalid tool result range");
		}
	}

	void deleteExpired();

}
