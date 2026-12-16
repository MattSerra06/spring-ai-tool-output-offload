package io.github.mattserra06.ai.toolresult;

import org.springframework.ai.chat.client.ChatClientRequest;

/**
 * Strategy for determining which stored results a chat request may access.
 * <p>
 * By default, {@link ToolResultAdvisor} generates a fresh scope for each request. To
 * share results across turns, resolve a stable scope that uniquely identifies the tenant,
 * authenticated principal and authorized conversation. Verify access on each request and
 * keep scope selection under server control.
 *
 * @see ToolResultAdvisor.Builder#scopeResolver(ToolResultScopeResolver)
 * @see ToolResultKey
 */
@FunctionalInterface
public interface ToolResultScopeResolver {

	/**
	 * Resolve the scope shared by all tool calls in this request.
	 * @param request the chat request before tool execution
	 * @return a non-blank scope containing valid Unicode
	 */
	String resolve(ChatClientRequest request);

}
