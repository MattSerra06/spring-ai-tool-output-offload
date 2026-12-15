package io.github.mattserra06.ai.toolresult;

import org.springframework.ai.chat.client.ChatClientRequest;

/**
 * Returns a trusted access scope for a request. To share results across turns, include
 * the tenant, authenticated principal and authorized conversation in the scope.
 */
@FunctionalInterface
public interface ToolResultScopeResolver {

	String resolve(ChatClientRequest request);

}
