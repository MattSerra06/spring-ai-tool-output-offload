package io.github.mattserra06.ai.toolresult;

import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

/** Searches only results accessible to the reader for this request. */
final class GrepToolResultCallback implements ToolCallback {

	static final String NAME = "grep_tool_result";

	private static final ToolDefinition DEFINITION = ToolDefinition.builder()
		.name(NAME)
		.description("Find non-overlapping literal matches in a saved tool result. "
				+ "Pass a match offset to read_tool_result for more context. "
				+ "Continue searching with nextOffset even if matches is empty. Keep the same query and pointer.")
		.inputSchema(
				"""
						{"type":"object","properties":{
						  "ref":{"type":"string","description":"Reference from a truncated result"},
						  "query":{"type":"string","minLength":1,"maxLength":1024,"description":"Case-sensitive literal, up to 1024 UTF-16 units"},
						  "offset":{"type":"integer","minimum":0,"description":"Use nextOffset to continue searching"},
						  "pointer":{"type":"string","maxLength":4096,"description":"Select a JSON subtree before searching"}
						},"required":["ref","query"],"additionalProperties":false}
						""")
		.build();

	private final ReadToolResultCallback reader;

	GrepToolResultCallback(ReadToolResultCallback reader) {
		this.reader = reader;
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
		return this.reader.retrieve(input, true);
	}

}
