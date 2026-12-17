package io.github.mattserra06.ai.toolresult;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;
import java.util.regex.Pattern;

import org.springframework.util.Assert;

/**
 * Opaque identifier for a stored tool result. Use {@link #of(String, UUID)} to derive the
 * key from the server's access scope and the reference shown to the model.
 *
 * @param value the SHA-256 digest encoded as 64 lowercase hexadecimal characters
 * @see ToolResultScopeResolver
 */
public record ToolResultKey(String value) {

	private static final Pattern KEY_PATTERN = Pattern.compile("[0-9a-f]{64}");

	/**
	 * Reconstitute a key from its encoded value.
	 * @param value the lowercase hexadecimal digest
	 * @throws IllegalArgumentException if the value is not a 64-digit lowercase
	 * hexadecimal string
	 */
	public ToolResultKey {
		Assert.isTrue(value != null && KEY_PATTERN.matcher(value).matches(), "Invalid tool result key");
	}

	static void checkScope(String scope) {
		Assert.hasText(scope, "A non-empty tool result scope is required");
		Assert.isTrue(StandardCharsets.UTF_8.newEncoder().canEncode(scope), "Invalid Unicode in tool result scope");
	}

	/**
	 * Derive a storage key for the given scope and reference. The same reference resolves
	 * to a different key in each scope.
	 * @param scope the trusted access scope for the request
	 * @param reference the UUID issued for this result
	 * @return the scoped storage key
	 * @throws IllegalArgumentException if the scope is blank or contains malformed
	 * Unicode, or the reference is {@code null}
	 */
	public static ToolResultKey of(String scope, UUID reference) {
		checkScope(scope);
		Assert.notNull(reference, "A reference is required");
		try {
			var digest = MessageDigest.getInstance("SHA-256");
			digest.update(scope.getBytes(StandardCharsets.UTF_8));
			return new ToolResultKey(
					HexFormat.of().formatHex(digest.digest(reference.toString().getBytes(StandardCharsets.US_ASCII))));
		}
		catch (NoSuchAlgorithmException ex) {
			throw new IllegalStateException(ex);
		}
	}
}
