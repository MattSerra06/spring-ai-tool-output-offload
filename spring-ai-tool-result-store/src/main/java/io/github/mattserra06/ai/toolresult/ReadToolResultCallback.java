package io.github.mattserra06.ai.toolresult;

import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.util.Map;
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
						+ "Optional JSON Pointer selects a subtree first. An optional literal query starts the page at the next match. "
						+ "If searching returns only nextOffset, repeat the query there.")
		.inputSchema(
				"""
						{"type":"object","properties":{
						  "ref":{"type":"string","description":"Reference from a truncated result"},
						  "offset":{"type":"integer","minimum":0,"description":"Use nextOffset from the previous page"},
						  "query":{"type":"string","maxLength":1024,"description":"Case-sensitive literal, up to 1024 UTF-16 units"},
						  "pointer":{"type":"string","maxLength":4096,"description":"JSON Pointer, e.g. /structuredContent/orders/5"}
						},"required":["ref"],"additionalProperties":false}
						""")
		.build();

	private final String scope;

	private final ToolResultStore store;

	private final ToolResultText text;

	private final int pageTokens;

	private final int maxScanChars;

	// A hint for sequential reads only. A concurrent read or a new conversation
	// can miss the hint without changing the meaning of the UTF-16 offset.
	private volatile Cursor cursor;

	private volatile SearchPositions searchPositions;

	ReadToolResultCallback(String scope, ToolResultStore store, ToolResultText text, int pageTokens) {
		this(scope, store, text, pageTokens, ToolResultLimits.DEFAULT_MAX_SCAN_CHARS);
	}

	ReadToolResultCallback(String scope, ToolResultStore store, ToolResultText text, int pageTokens, int maxScanChars) {
		this.maxScanChars = maxScanChars;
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
		return retrieve(input, false);
	}

	String retrieve(String input, boolean grep) {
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
		if (pointer.length() > 4096) {
			return ToolResultText.error("JSON Pointer exceeds 4096 UTF-16 units");
		}
		if ((grep && query.isEmpty()) || query.length() > 1024
				|| !StandardCharsets.UTF_8.newEncoder().canEncode(query)) {
			return ToolResultText.error("Expected a literal query of 1 to 1024 UTF-16 units");
		}
		return retrieve(key(ref), offset, pointer, query, grep);
	}

	private long bytePosition(ToolResultKey key, int offset) {
		if (offset == 0) {
			return 0;
		}
		Cursor previous = this.cursor;
		if (previous != null && previous.key().equals(key) && previous.offset() == offset) {
			return previous.byteOffset();
		}
		SearchPositions positions = this.searchPositions;
		return positions != null && positions.key().equals(key) ? positions.offsets().getOrDefault(offset, -1L) : -1;
	}

	private String retrieve(ToolResultKey key, int offset, String pointer, String query, boolean grep) {
		long position = pointer.isEmpty() ? bytePosition(key, offset) : -1;
		if (position >= 0 && query.isEmpty()) {
			return readPage(key, offset, position);
		}
		long byteOffset = Math.max(0, position);
		try (var stream = this.store.openStream(key, byteOffset).orElse(null)) {
			if (stream == null) {
				return ToolResultText.error("Unknown or expired reference");
			}
			Reader source = new InputStreamReader(stream, StandardCharsets.UTF_8);
			if (!pointer.isEmpty()) {
				JsonNode selected = ToolResultText.JSON.reader().at(pointer).readTree(source);
				if (selected == null || selected.isMissingNode()) {
					return ToolResultText.error("JSON Pointer not found");
				}
				String value = selected.isString() ? selected.asString()
						: ToolResultText.JSON.writeValueAsString(selected);
				if (value.codePoints().anyMatch(c -> c >= Character.MIN_SURROGATE && c <= Character.MAX_SURROGATE)) {
					return ToolResultText.error("Invalid Unicode in selected value");
				}
				source = new StringReader(value);
			}
			var scanner = new ToolResultScanner(source, position >= 0 ? offset : 0, byteOffset);
			if (!scanner.seek(offset)) {
				return ToolResultText.error("Invalid offset");
			}
			if (grep) {
				var page = new ToolResultSearch(this.text, this.pageTokens, this.maxScanChars).search(scanner, query);
				if (pointer.isEmpty()) {
					this.searchPositions = new SearchPositions(key, page.positions());
				}
				return page.json();
			}
			int end = scanner.endAfter(this.maxScanChars);
			if (!query.isEmpty() && !scanner.find(query, end)) {
				if (scanner.hasMore()) {
					if (pointer.isEmpty()) {
						this.cursor = new Cursor(key, scanner.offset(), scanner.byteOffset());
					}
					return ToolResultText.JSON.writeValueAsString(Map.of("nextOffset", scanner.offset()));
				}
				return ToolResultText.error("No match");
			}
			int length = (int) Math.min(Integer.MAX_VALUE, 4L * this.pageTokens + 2);
			var page = this.text.renderPage(scanner.peek(length), scanner.offset(), this.pageTokens);
			if (pointer.isEmpty() && page.consumed() > 0) {
				scanner.advance(page.consumed());
				this.cursor = new Cursor(key, scanner.offset(), scanner.byteOffset());
			}
			return page.json();
		}
		catch (JacksonException | IllegalArgumentException ex) {
			return ToolResultText.error("Invalid JSON or JSON Pointer");
		}
		catch (IOException | RuntimeException ex) {
			return unavailable(ex);
		}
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
		var page = this.text.renderPage(window, offset, this.pageTokens);
		if (page.consumed() > 0) {
			int consumedBytes = window.substring(0, page.consumed()).getBytes(StandardCharsets.UTF_8).length;
			this.cursor = new Cursor(key, offset + page.consumed(), byteOffset + consumedBytes);
		}
		return page.json();
	}

	private static String unavailable(Exception ex) {
		logger.warn("Tool result read failed (" + ex.getClass().getSimpleName() + ")");
		return ToolResultText.error("Tool result storage unavailable");
	}

	// One grep page only. Never cache content or bypass the store's expiry check.
	private record SearchPositions(ToolResultKey key, Map<Integer, Long> offsets) {
	}

	private record Cursor(ToolResultKey key, int offset, long byteOffset) {
	}

}
