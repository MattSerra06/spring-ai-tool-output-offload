package io.github.mattserra06.ai.toolresult;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Arrays;
import java.util.Optional;

/**
 * Strategy for storing the original text of a tool result under a scoped key.
 * <p>
 * Implementations must support concurrent access and treat expired results as missing
 * even before {@link #deleteExpired()} runs. Reads do not extend the lifetime of a
 * result.
 * <p>
 * The default range and stream operations load the entire result via
 * {@link #find(ToolResultKey)}. Override both for efficient access to large results.
 *
 * @see ToolResultKey#of(String, java.util.UUID)
 * @see FileSystemToolResultStore
 */
public interface ToolResultStore {

	/**
	 * Save a new result. Use a fresh key for each result since readers may reuse byte
	 * positions across calls.
	 * @param key the scoped storage key
	 * @param content the complete tool output
	 * @param expiresAt the instant from which the result is unavailable
	 */
	void save(ToolResultKey key, String content, Instant expiresAt);

	/**
	 * Look up the complete result.
	 * @param key the scoped storage key
	 * @return the original text, or an empty optional if missing or expired
	 */
	Optional<String> find(ToolResultKey key);

	/**
	 * Open a stream over the UTF-8 result. The caller must close the stream.
	 * @param key the scoped storage key
	 * @param byteOffset the zero-based byte position in the result
	 * @return a stream positioned at the requested offset or EOF if beyond the end, or an
	 * empty optional if the result is missing or expired
	 * @throws IllegalArgumentException if the offset is outside the supported range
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
	 * Read a range of raw UTF-8 bytes. A range may split a multi-byte character.
	 * @param key the scoped storage key
	 * @param offset the zero-based byte position in the result
	 * @param length the number of bytes to read
	 * @return the requested bytes up to EOF (an empty array at or beyond EOF), or an
	 * empty optional if the result is missing or expired
	 * @throws IllegalArgumentException if the range is invalid
	 */
	default Optional<byte[]> read(ToolResultKey key, long offset, int length) {
		checkRange(offset, length);
		return find(key).map(value -> {
			byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
			int start = (int) Math.min(offset, bytes.length);
			return Arrays.copyOfRange(bytes, start, start + Math.min(length, bytes.length - start));
		});
	}

	/**
	 * Validate a byte range, allowing room for an eight-byte expiry header.
	 * @param offset the zero-based byte position
	 * @param length the number of bytes to read, or zero to validate only the offset
	 * @throws IllegalArgumentException if either argument is negative or the offset
	 * exceeds {@code Long.MAX_VALUE - Long.BYTES}
	 */
	static void checkRange(long offset, int length) {
		if (offset < 0 || offset > Long.MAX_VALUE - Long.BYTES || length < 0) {
			throw new IllegalArgumentException("Invalid tool result range");
		}
	}

	/**
	 * Reclaim storage for expired results. Schedule this operation when managing the
	 * store outside Spring Boot auto-configuration.
	 */
	void deleteExpired();

}
