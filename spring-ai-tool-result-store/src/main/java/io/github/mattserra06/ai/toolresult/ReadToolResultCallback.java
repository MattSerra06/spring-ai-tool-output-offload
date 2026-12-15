package io.github.mattserra06.ai.toolresult;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

/** Local to one prepared request. No authorization data travels in MCP metadata. */
final class ReadToolResultCallback implements ToolCallback {

	private static final Log logger = LogFactory.getLog(ReadToolResultCallback.class);

	static final String NAME = "read_tool_result";

	private static final ToolDefinition DEFINITION = ToolDefinition.builder()
		.name(NAME)
		.description(
				"Read a saved tool result without repeating its action. Start at offset 0. Continue with nextOffset. "
						+ "Optional JSON Pointer selects a subtree first. An optional literal query starts the page at the next match.")
		.inputSchema("""
				{"type":"object","properties":{
				  "ref":{"type":"string","description":"Reference from a truncated result"},
				  "offset":{"type":"integer","minimum":0,"description":"Use nextOffset from the previous page"},
				  "query":{"type":"string","description":"Literal case-sensitive text"},
				  "pointer":{"type":"string","description":"JSON Pointer, e.g. /structuredContent/orders/5"}
				},"required":["ref"],"additionalProperties":false}
				""")
		.build();

	private final String scope;

	private final ToolResultStore store;

	private final ToolResultText text;

	private final int pageTokens;

	// A hint for sequential reads only. A concurrent read or a new conversation
	// can miss the hint without changing the meaning of the UTF-16 offset.
	private volatile Cursor cursor;

	ReadToolResultCallback(String scope, ToolResultStore store, ToolResultText text, int pageTokens) {
		this.scope = scope;
		this.store = store;
		this.text = text;
		this.pageTokens = pageTokens;
	}

	ToolResultKey key(UUID ref) {
		return ToolResultKey.of(this.scope, ref);
	}

	@Override
	public ToolDefinition getToolDefinition() {
		return DEFINITION;
	}

	@Override
	public String call(String input, ToolContext context) {
		return call(input);
	}

	@Override
	public String call(String input) {
		JsonNode args;
		UUID ref;
		try {
			args = ToolResultText.JSON.readTree(input);
			String supplied = args.path("ref").asString("");
			ref = UUID.fromString(supplied);
			if (!ref.toString().equalsIgnoreCase(supplied)) {
				return ToolResultText.error("Invalid reference");
			}
		}
		catch (JacksonException | IllegalArgumentException ex) {
			return ToolResultText.error("Invalid request or reference");
		}
		// In strict tool schemas a provider may send null for omitted arguments.
		if (args.hasNonNull("offset") && (!args.get("offset").isIntegralNumber()
				|| !args.get("offset").canConvertToInt() || args.get("offset").intValue() < 0)) {
			return ToolResultText.error("Invalid offset");
		}
		if ((args.hasNonNull("query") && !args.get("query").isString())
				|| (args.hasNonNull("pointer") && !args.get("pointer").isString())) {
			return ToolResultText.error("Expected string query and JSON Pointer");
		}
		int offset = args.hasNonNull("offset") ? args.get("offset").intValue() : 0;
		String pointer = args.path("pointer").asString("");
		String query = args.path("query").asString("");
		ToolResultKey key = key(ref);
		Cursor previous = this.cursor;
		boolean sequential = offset == 0
				|| (previous != null && previous.key().equals(key) && previous.offset() == offset);
		if (pointer.isEmpty() && query.isEmpty() && sequential) {
			return readPage(key, offset, offset == 0 ? 0 : previous.byteOffset());
		}
		String content;
		try {
			content = this.store.find(key).orElse(null);
		}
		catch (RuntimeException ex) {
			return unavailable(ex);
		}
		if (content == null) {
			return ToolResultText.error("Unknown or expired reference");
		}
		if (!pointer.isEmpty()) {
			try {
				JsonNode selected = ToolResultText.JSON.readTree(content).at(pointer);
				if (selected.isMissingNode()) {
					return ToolResultText.error("JSON Pointer not found");
				}
				content = selected.isString() ? selected.asString() : ToolResultText.JSON.writeValueAsString(selected);
			}
			catch (JacksonException | IllegalArgumentException ex) {
				return ToolResultText.error("Invalid JSON or JSON Pointer");
			}
		}
		return this.text.page(content, offset, query, this.pageTokens);
	}

	private String readPage(ToolResultKey key, int offset, long byteOffset) {
		// The renderer considers at most four UTF-16 units per budget token.
		// Three bytes per unit plus one code point of lookahead keeps a partial
		// trailing UTF-8 sequence outside the visible part of the window.
		int limit = (int) Math.min(Integer.MAX_VALUE, 12L * this.pageTokens + 4);
		byte[] bytes;
		try {
			bytes = this.store.read(key, byteOffset, limit).orElse(null);
		}
		catch (RuntimeException ex) {
			return unavailable(ex);
		}
		if (bytes == null) {
			return ToolResultText.error("Unknown or expired reference");
		}
		String window = new String(bytes, StandardCharsets.UTF_8);
		var page = this.text.renderPage(window, 0, offset, this.pageTokens);
		if (page.consumed() > 0) {
			int consumedBytes = window.substring(0, page.consumed()).getBytes(StandardCharsets.UTF_8).length;
			this.cursor = new Cursor(key, offset + page.consumed(), byteOffset + consumedBytes);
		}
		return page.json();
	}

	private static String unavailable(RuntimeException ex) {
		logger.warn("Tool result read failed (" + ex.getClass().getSimpleName() + ")");
		return ToolResultText.error("Tool result storage unavailable");
	}

	private record Cursor(ToolResultKey key, int offset, long byteOffset) {
	}

}
