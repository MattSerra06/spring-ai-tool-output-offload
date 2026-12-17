package io.github.mattserra06.ai.toolresult;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.StringReader;
import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;

import org.jspecify.annotations.Nullable;
import tools.jackson.core.JacksonException;
import tools.jackson.core.exc.JacksonIOException;
import tools.jackson.core.filter.FilteringParserDelegate;
import tools.jackson.core.filter.JsonPointerBasedFilter;
import tools.jackson.core.filter.TokenFilter;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectReader;

import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

/**
 * Reads one request's stored results and shares the same scope and positioning hints with
 * {@link GrepToolResultCallback}. Validate model arguments before accessing storage. Only
 * raw reads may reuse text checkpoints or search in the store.
 */
final class ReadToolResultCallback implements ToolCallback {

	private static final Log logger = LogFactory.getLog(ReadToolResultCallback.class);

	static final String NAME = "read_tool_result";

	// Allow a fully escaped query and pointer while bounding the argument tree.
	private static final int MAX_ARGUMENT_CHARS = 64 * 1024;

	private static final ToolDefinition DEFINITION = ToolDefinition.builder()
		.name(NAME)
		.description("Read a passage at an offset (default 0) or the next literal match. "
				+ "Resume at nextOffset with the same pointer. Repeat query only on empty pages.")
		.inputSchema("""
				{"type":"object","properties":{
				  "ref":{"type":"string","description":"Saved result reference"},
				  "offset":{"type":"integer","minimum":0,"description":"UTF-16 position"},
				  "query":{"type":"string","maxLength":1024,"description":"Case-sensitive literal"},
				  "pointer":{"type":"string","maxLength":4096,"description":"JSON Pointer. Omit for text."}
				},"required":["ref"],"additionalProperties":false}
				""")
		.build();

	// After seeking into an already validated document, enclosing delimiters
	// and siblings will follow the one selected value.
	private static final ObjectReader SINGLE_VALUE = ToolResultText.JSON.reader()
		.without(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

	private final String scope;

	private final ToolResultStore store;

	private final ToolResultText text;

	private final int pageTokens;

	private final int maxScanChars;

	private final @Nullable ToolResultMetrics metrics;

	private final ToolResultCheckpoints checkpoints = new ToolResultCheckpoints();

	// Spring AI normally passes the same immutable String back to the batch processor.
	// Keep just the last measurement without extending the lifetime of the page.
	private volatile PageMeasurement lastPage;

	ReadToolResultCallback(String scope, ToolResultStore store, ToolResultText text, int pageTokens) {
		this(scope, store, text, pageTokens, ToolResultLimits.DEFAULT_MAX_SCAN_CHARS);
	}

	ReadToolResultCallback(String scope, ToolResultStore store, ToolResultText text, int pageTokens, int maxScanChars) {
		this(scope, store, text, pageTokens, maxScanChars, null);
	}

	ReadToolResultCallback(String scope, ToolResultStore store, ToolResultText text, int pageTokens, int maxScanChars,
			@Nullable ToolResultMetrics metrics) {
		this.metrics = metrics;
		this.maxScanChars = maxScanChars;
		this.scope = scope;
		this.store = store;
		this.text = text;
		this.pageTokens = pageTokens;
	}

	void rememberLength(ToolResultKey key, String content) {
		if (this.store instanceof SearchableToolResultStore) {
			// A non-ASCII prefix rules out single-byte search. Bound the work on
			// save and leave verification of the full result to the store.
			int end = Math.min(content.length(), 1024);
			for (int i = 0; i < end; i++) {
				if (content.charAt(i) >= 0x80) {
					return;
				}
			}
			this.checkpoints.rememberLength(key, content.length());
		}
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
		if (input != null && input.length() > MAX_ARGUMENT_CHARS) {
			return ToolResultText.error("Tool arguments exceed " + MAX_ARGUMENT_CHARS + " UTF-16 units");
		}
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
		GrepContext context;
		try {
			context = grep ? GrepContext.from(args) : GrepContext.NONE;
		}
		catch (IllegalArgumentException ex) {
			return ToolResultText.error(ex.getMessage());
		}
		var key = key(ref);
		var request = new Retrieval(offset, pointer, query, grep, context);
		if (this.metrics == null) {
			return retrieve(key, request);
		}
		long start = System.nanoTime();
		try {
			return retrieve(key, request);
		}
		finally {
			this.metrics.recordRetrieval(start, grep);
		}
	}

	private String retrieve(ToolResultKey key, Retrieval request) {
		try {
			if (!request.pointer().isEmpty()) {
				return readSelection(key, request);
			}
			if (!request.query().isEmpty() && this.store instanceof SearchableToolResultStore searchable) {
				int length = this.checkpoints.length(key);
				if (request.offset() <= length) {
					var search = new ToolResultSearch(this.text, this.pageTokens, this.maxScanChars);
					var result = search.search(searchable, key, request.query(), request.offset(), length,
							request.grep(), request.context());
					if (result.isPresent()) {
						// A completed native search guarantees one byte per UTF-16 unit,
						// even on a miss. Never infer this from a scanned prefix.
						this.checkpoints.rememberAscii(key);
						var page = result.get();
						return measuredPage(page.json(), page.tokens());
					}
				}
			}
			return scanRaw(key, request);
		}
		catch (IOException | RuntimeException ex) {
			return unavailable(ex);
		}
	}

	private String scanRaw(ToolResultKey key, Retrieval request) throws IOException {
		int offset = request.offset();
		int start = Math.max(0, offset - request.context().prefixLength());
		boolean ascii = this.checkpoints.isAscii(key, offset);
		var origin = ascii ? new ToolResultCheckpoints.Checkpoint(key, start, start)
				: this.checkpoints.floor(key, start);
		if (request.query().isEmpty() && origin.offset() == offset) {
			return readPage(key, offset, origin.byteOffset(), ascii);
		}
		try (var stream = this.store.openStream(key, origin.byteOffset()).orElse(null)) {
			if (stream == null) {
				return ToolResultText.error("Unknown or expired reference");
			}
			var source = new InputStreamReader(stream, StandardCharsets.UTF_8.newDecoder());
			var scanner = new ToolResultScanner(source, origin.offset(), origin.byteOffset(),
					(units, bytes) -> this.checkpoints.remember(key, units, bytes));
			return scan(key, scanner, request, true);
		}
	}

	// A JSON selection has its own offsets. Never apply or populate raw byte hints.
	private String readSelection(ToolResultKey key, Retrieval request) throws IOException {
		long start = this.checkpoints.selection(key, request.pointer());
		try (InputStream stream = this.store.openStream(key, start).orElse(null)) {
			if (stream == null) {
				return ToolResultText.error("Unknown or expired reference");
			}
			JsonNode selected = start == 0 ? select(key, request.pointer(), stream) : SINGLE_VALUE.readTree(stream);
			if (selected == null || selected.isMissingNode()) {
				return ToolResultText.error("JSON Pointer not found");
			}
			String value = selected.isString() ? selected.asString() : ToolResultText.JSON.writeValueAsString(selected);
			if (value.codePoints().anyMatch(c -> c >= Character.MIN_SURROGATE && c <= Character.MAX_SURROGATE)) {
				return ToolResultText.error("Invalid Unicode in selected value");
			}
			// Jackson already resolved escapes in a selected string. A literal
			// backslash followed by n in that value is part of the text.
			var selection = selected.isString() ? request.decoded() : request;
			return scan(key, new ToolResultScanner(new StringReader(value), 0, 0), selection, false);
		}
		catch (JacksonIOException ex) {
			return unavailable(ex);
		}
		catch (JacksonException | IllegalArgumentException ex) {
			return ToolResultText.error("Invalid JSON or JSON Pointer");
		}
	}

	// Use the same filter as ObjectReader.at(), but capture the UTF-8 token start.
	// Only reuse it once readTree has validated the suffix of this immutable result.
	private @Nullable JsonNode select(ToolResultKey key, String pointer, InputStream stream) {
		var filter = new JsonPointerBasedFilter(pointer);
		try (var parser = new FilteringParserDelegate(ToolResultText.JSON.createParser(stream), filter,
				TokenFilter.Inclusion.ONLY_INCLUDE_ALL, false)) {
			if (parser.nextToken() == null) {
				return null;
			}
			long start = parser.currentTokenLocation().getByteOffset();
			JsonNode selected = ToolResultText.JSON.reader().readTree(parser);
			// Strings and containers are self-delimiting. Numbers in particular
			// can require whitespace when reparsed at the root of a stream.
			if (start > 0 && (selected.isString() || selected.isContainer())) {
				this.checkpoints.rememberSelection(key, pointer, start);
			}
			return selected;
		}
	}

	private String scan(ToolResultKey key, ToolResultScanner scanner, Retrieval request, boolean raw)
			throws IOException {
		int offset = request.offset();
		String query = request.query();
		GrepContext context = request.context();
		scanner.retainPrefix(context.prefixLength());
		int start = scanner.offset();
		if (!scanner.seek(offset)) {
			return ToolResultText.error("Invalid offset");
		}
		if (raw && offset > start) {
			this.checkpoints.remember(key, offset, scanner.byteOffset());
		}
		if (request.grep()) {
			var page = new ToolResultSearch(this.text, this.pageTokens, this.maxScanChars).search(scanner, query,
					context);
			return raw ? rememberPage(key, page) : measuredPage(page.json(), page.tokens());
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

	private String readPage(ToolResultKey key, int offset, long byteOffset, boolean ascii) {
		// The renderer considers at most four UTF-16 units per budget token.
		// Three bytes per unit plus one code point of lookahead keeps a partial
		// trailing UTF-8 sequence outside the visible part of the window.
		int limit = (int) Math.min(Integer.MAX_VALUE, ascii ? 4L * this.pageTokens + 2 : 12L * this.pageTokens + 4);
		byte[] bytes = this.store.read(key, byteOffset, limit).orElse(null);
		if (bytes == null) {
			return ToolResultText.error("Unknown or expired reference");
		}
		String window = new String(bytes, StandardCharsets.UTF_8);
		var page = this.text.renderPage(window, offset, this.pageTokens);
		if (!ascii && page.consumed() > 0) {
			long consumedBytes = ToolResultScanner.utf8Length(window, 0, page.consumed());
			this.checkpoints.remember(key, offset + page.consumed(), byteOffset + consumedBytes);
		}
		return measuredPage(page.json(), page.tokens());
	}

	private String rememberPage(ToolResultKey key, ToolResultSearch.Page page) {
		page.positions().forEach((units, bytes) -> this.checkpoints.remember(key, units, bytes));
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

	private record Retrieval(int offset, String pointer, String query, boolean grep, GrepContext context) {

		Retrieval decoded() {
			return this.context == GrepContext.NONE ? this
					: new Retrieval(this.offset, this.pointer, this.query, this.grep, this.context.decoded());
		}

	}

	private record PageMeasurement(WeakReference<String> json, int tokens) {
	}

	private String unavailable(Exception ex) {
		if (this.metrics != null) {
			this.metrics.recordReadFailure();
		}
		logger.warn("Tool result read failed (" + ex.getClass().getSimpleName() + ")");
		return ToolResultText.error("Tool result storage unavailable");
	}

}
