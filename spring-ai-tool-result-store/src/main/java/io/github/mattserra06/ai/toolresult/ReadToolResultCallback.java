package io.github.mattserra06.ai.toolresult;

import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.io.StringReader;
import java.lang.ref.WeakReference;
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

	private final ToolResultCheckpoints checkpoints = new ToolResultCheckpoints();

	// Spring AI normally passes the same immutable String back to the batch processor.
	// Keep just the last measurement without extending the lifetime of the page.
	private volatile PageMeasurement lastPage;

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

	private String retrieve(ToolResultKey key, int offset, String pointer, String query, boolean grep) {
		boolean raw = pointer.isEmpty();
		var origin = raw ? this.checkpoints.floor(key, offset) : new ToolResultCheckpoints.Checkpoint(key, 0, 0);
		if (raw && origin.offset() == offset && query.isEmpty()) {
			return readPage(key, offset, origin.byteOffset());
		}
		try (var stream = this.store.openStream(key, origin.byteOffset()).orElse(null)) {
			if (stream == null) {
				return ToolResultText.error("Unknown or expired reference");
			}
			Reader source;
			if (raw) {
				source = new InputStreamReader(stream, StandardCharsets.UTF_8.newDecoder());
			}
			else {
				JsonNode selected = ToolResultText.JSON.reader().at(pointer).readTree(stream);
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
			var scanner = new ToolResultScanner(source, origin.offset(), origin.byteOffset(),
					raw ? (units, bytes) -> this.checkpoints.remember(key, units, bytes) : null);
			if (!scanner.seek(offset)) {
				return ToolResultText.error("Invalid offset");
			}
			if (raw && offset > origin.offset()) {
				this.checkpoints.remember(key, offset, scanner.byteOffset());
			}
			if (grep) {
				var page = new ToolResultSearch(this.text, this.pageTokens, this.maxScanChars).search(scanner, query);
				if (raw) {
					page.positions().forEach((units, bytes) -> this.checkpoints.remember(key, units, bytes));
				}
				return measuredPage(page.json(), page.tokens());
			}
			int end = scanner.endAfter(this.maxScanChars);
			if (!query.isEmpty() && !scanner.find(query, end)) {
				if (scanner.hasMore()) {
					if (raw) {
						this.checkpoints.remember(key, scanner.offset(), scanner.byteOffset());
					}
					return ToolResultText.JSON.writeValueAsString(Map.of("nextOffset", scanner.offset()));
				}
				return ToolResultText.error("No match");
			}
			int length = (int) Math.min(Integer.MAX_VALUE, 4L * this.pageTokens + 2);
			var page = this.text.renderPage(scanner.peek(length), scanner.offset(), this.pageTokens);
			if (raw && page.consumed() > 0) {
				scanner.advance(page.consumed());
				this.checkpoints.remember(key, scanner.offset(), scanner.byteOffset());
			}
			return measuredPage(page.json(), page.tokens());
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
			this.checkpoints.remember(key, offset + page.consumed(), byteOffset + consumedBytes);
		}
		return measuredPage(page.json(), page.tokens());
	}

	private String measuredPage(String json, int tokens) {
		if (tokens >= 0) {
			this.lastPage = new PageMeasurement(new WeakReference<>(json), tokens);
		}
		return json;
	}

	ToolResultTokenCounter.Estimate estimatePage(String json, ToolResultText counter) {
		PageMeasurement page = this.lastPage;
		if (page != null && this.text == counter && page.json().refersTo(json)) {
			return new ToolResultTokenCounter.Estimate(page.tokens(), json.length());
		}
		return counter.estimate(json, Integer.MAX_VALUE);
	}

	private record PageMeasurement(WeakReference<String> json, int tokens) {
	}

	private static String unavailable(Exception ex) {
		logger.warn("Tool result read failed (" + ex.getClass().getSimpleName() + ")");
		return ToolResultText.error("Tool result storage unavailable");
	}

}
