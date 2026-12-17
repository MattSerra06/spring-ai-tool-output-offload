package io.github.mattserra06.ai.toolresult;

import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

/** Searches only results accessible to the reader for this request. */
final class GrepToolResultCallback implements ToolCallback {

	static final String NAME = "grep_tool_result";

	private static final ToolDefinition DEFINITION = ToolDefinition.builder()
		.name(NAME)
		.description("Find literal matches. offset marks the hit, contentOffset the start of the excerpt. "
				+ "Set before/after for adjacent lines. "
				+ "Resume at nextOffset even on empty pages. Keep other arguments.")
		.inputSchema("""
				{"type":"object","properties":{
				  "ref":{"type":"string","description":"Saved result reference"},
				  "query":{"type":"string","minLength":1,"maxLength":1024,"description":"Case-sensitive literal"},
				  "offset":{"type":"integer","minimum":0,"description":"UTF-16 position"},
				  "before":{"type":"integer","minimum":0,"maximum":5},
				  "after":{"type":"integer","minimum":0,"maximum":5},
				  "group":{"type":"boolean","description":"Merge overlapping line context and list hit offsets"},
				  "pointer":{"type":"string","maxLength":4096,"description":"JSON Pointer. Omit for text."}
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
