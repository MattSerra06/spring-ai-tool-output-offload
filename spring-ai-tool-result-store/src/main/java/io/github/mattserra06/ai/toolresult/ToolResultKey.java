package io.github.mattserra06.ai.toolresult;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;

import org.springframework.util.Assert;

/**
 * Opaque storage identifier derived from both the server's scope and the public
 * reference.
 */
public record ToolResultKey(String value) {

	public ToolResultKey {
		Assert.isTrue(value != null && value.matches("[0-9a-f]{64}"), "Invalid tool result key");
	}

	static void checkScope(String scope) {
		Assert.hasText(scope, "A non-empty tool result scope is required");
		Assert.isTrue(StandardCharsets.UTF_8.newEncoder().canEncode(scope), "Invalid Unicode in tool result scope");
	}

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
