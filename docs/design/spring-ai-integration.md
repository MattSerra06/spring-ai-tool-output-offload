# How the starter integrates with Spring AI

[Code guide](../README.md) · [Configuration](../../README.md#configuration) · [Agent design choices](agent-harnesses.md)

A result can enter the model's context as soon as the tool loop starts its next iteration. The starter therefore processes the latest `ToolResponseMessage` as the tool manager returns it. This page describes that integration for Spring AI 2.1.0, Spring Boot 4.2.0 and Java 21.

![The advisor delegates tool execution and routes oversized text and retrieval requests through the same store](../images/tool-result-architecture.svg)

## Why the manager sees the whole batch

[DefaultChatClient][0] accepts annotated objects, callbacks and providers. [DefaultChatClientUtils][1] resolves providers while it builds the request. The [Boot resolver][2] excludes MCP providers from its initial collection. Wrapping only the callbacks registered as beans would miss tools supplied at request time.

[DefaultToolCallingManager][6] executes callbacks, handles convertible exceptions and decides whether to return the batch directly. It [appends the assistant message and tool responses to the history][7]. At this point the decorator has all the results for one assistant turn and can enforce a combined budget. Processing only the final client response would leave earlier model calls exposed to the full output.

Both the [blocking][8] and [streaming][9] loops use that history. The advisor prepares the callbacks before the loop captures its options. For streams, each subscription creates a fresh reader. The [sequence diagram](../README.md#follow-one-tool-result) follows a lookup through these components.

## What Spring Boot configures

- The [file starter](../../spring-ai-starter-tool-result-store) brings in the [core library](../../spring-ai-tool-result-store) and [auto-configuration](../../spring-ai-autoconfigure-tool-result-store).
- The [JDBC starter](../../spring-ai-starter-tool-result-store-jdbc) adds [JDBC storage](../../spring-ai-tool-result-store-jdbc) and Spring Boot JDBC support. The application supplies the database driver.
- When the conditions for automatic tool calling are met, the starter provides a `ToolResultAdvisor.Builder` for the [standard client][10]. Spring AI copies that builder for each request and configures conversation history.

Only the advisor's manager is decorated. The application keeps its [configured manager][11], including its confirmation and call limit policies. Calling that manager directly, including a manual confirmation resume, bypasses the decorator. Outside Boot, [register the advisor explicitly](../../README.md#manual-wiring).

### Tool Search and custom advisors

A user-supplied `ToolCallingAdvisor.Builder` takes precedence. Spring AI Tool Search [rebuilds its callbacks on each turn][15] and [interprets the search response as a list of tool names][16]. Enabling it does not automatically compose the two advisors.

For requests with tools, the storage advisor registers `read_tool_result` and `grep_tool_result` up front. It rejects conflicting names before execution. If another advisor removes the reader from the options, the processor leaves the batch intact. This prevents a model from receiving a reference it cannot use. The [six-row benchmark](../benchmarks.md#what-gets-stored) measures the input cost of the two definitions even when nothing is saved.

## What crosses the model boundary

The processor considers results made of one text part. It leaves composite media intact. A fully direct batch returns to the application unchanged. A mixed batch that Spring AI sends back to the model is eligible for reduction.

1. Estimate the text in the latest batch and reserve references for oversized results.
2. If the combined budget is still exceeded, reduce repeatable pages first, then select remaining action results by decreasing size. An impossible plan fails before writing.
3. Save the original text. Measure the final JSON envelope, including escaping, and distribute the remaining tokens among previews. When a write fails, the response has `recoverable: false` and no reference.
4. Rebuild only the last message. Copy its metadata and replace [structured parts][13] by position, preserving order even for repeated or missing IDs. Start with an empty [message builder][14] because adding parts appends to the list.

Business tools have already run when the processor sees the batch. Retrying the whole operation can repeat side effects. Spring AI observations may already contain the complete output. See [failure handling](../../README.md#isolation-and-failure-handling) and [processor metrics](../../README.md#metrics).

## MCP and access control

The classic [synchronous][3] and [asynchronous][4] MCP callbacks serialize `response.content()`. The [structured variant][5] can include `structuredContent`. The store preserves the text returned by the callback. A JSON Pointer can select a field in that text, but cannot recover data the callback omitted.

The reader and grep callback share a request scope. The processor locates the reader by type in the request options, so thread switches do not require a thread-local identity. Keep scope information in the advisor parameters. The [default MCP metadata converter][12] can forward tool context entries to the server.

For cross-turn access, authorize the tenant, principal and conversation on every request. The store derives a key from the server-controlled scope and the opaque reference. Every lookup checks expiry. Neither a cached position nor a known UUID grants access.

## Which tests cover the integration?

The [test guide](../README.md#verify-a-change) links the executable examples, blocking and streaming tests, real MCP client and server over standard I/O, and PostgreSQL retrieval tests. The [build instructions](../../README.md#build-and-test) explain how to enable PostgreSQL coverage. No provider key is needed.

[0]: https://github.com/spring-projects/spring-ai/blob/v2.1.0/spring-ai-client-chat/src/main/java/org/springframework/ai/chat/client/DefaultChatClient.java#L1082-L1125
[1]: https://github.com/spring-projects/spring-ai/blob/v2.1.0/spring-ai-client-chat/src/main/java/org/springframework/ai/chat/client/DefaultChatClientUtils.java#L103-L126
[2]: https://github.com/spring-projects/spring-ai/blob/v2.1.0/auto-configurations/models/tool/spring-ai-autoconfigure-model-tool/src/main/java/org/springframework/ai/model/tool/autoconfigure/ToolCallingAutoConfiguration.java#L83-L115
[3]: https://github.com/spring-projects/spring-ai/blob/v2.1.0/mcp/common/src/main/java/org/springframework/ai/mcp/SyncMcpToolCallback.java#L125-L158
[4]: https://github.com/spring-projects/spring-ai/blob/v2.1.0/mcp/common/src/main/java/org/springframework/ai/mcp/AsyncMcpToolCallback.java#L125-L159
[5]: https://github.com/spring-projects/spring-ai/blob/v2.1.0/mcp/common/src/main/java/org/springframework/ai/mcp/modern/client/ModernToolCalls.java#L100-L115
[6]: https://github.com/spring-projects/spring-ai/blob/v2.1.0/spring-ai-model/src/main/java/org/springframework/ai/model/tool/DefaultToolCallingManager.java#L364-L418
[7]: https://github.com/spring-projects/spring-ai/blob/v2.1.0/spring-ai-model/src/main/java/org/springframework/ai/model/tool/DefaultToolCallingManager.java#L487-L493
[8]: https://github.com/spring-projects/spring-ai/blob/v2.1.0/spring-ai-client-chat/src/main/java/org/springframework/ai/chat/client/advisor/ToolCallingAdvisor.java#L198-L241
[9]: https://github.com/spring-projects/spring-ai/blob/v2.1.0/spring-ai-client-chat/src/main/java/org/springframework/ai/chat/client/advisor/ToolCallingAdvisor.java#L397-L449
[10]: https://github.com/spring-projects/spring-ai/blob/v2.1.0/auto-configurations/models/chat/client/spring-ai-autoconfigure-model-chat-client/src/main/java/org/springframework/ai/model/chat/client/autoconfigure/ChatClientAutoConfiguration.java#L97-L129
[11]: https://github.com/spring-projects/spring-ai/blob/v2.1.0/auto-configurations/models/tool/spring-ai-autoconfigure-model-tool/src/main/java/org/springframework/ai/model/tool/autoconfigure/ToolCallingAutoConfiguration.java#L145-L200
[12]: https://github.com/spring-projects/spring-ai/blob/v2.1.0/mcp/common/src/main/java/org/springframework/ai/mcp/ToolContextToMcpMetaConverter.java#L46-L59
[13]: https://github.com/spring-projects/spring-ai/blob/v2.1.0/spring-ai-model/src/main/java/org/springframework/ai/chat/messages/part/ToolResultPart.java#L27-L91
[14]: https://github.com/spring-projects/spring-ai/blob/v2.1.0/spring-ai-model/src/main/java/org/springframework/ai/chat/messages/ToolResponseMessage.java#L186-L216
[15]: https://github.com/spring-projects/spring-ai/blob/v2.1.0/advisors/spring-ai-tool-search-advisor/src/main/java/org/springframework/ai/chat/client/advisor/toolsearch/ToolSearchToolCallingAdvisor.java#L242-L271
[16]: https://github.com/spring-projects/spring-ai/blob/v2.1.0/advisors/spring-ai-tool-search-advisor/src/main/java/org/springframework/ai/chat/client/advisor/toolsearch/ToolSearchToolCallingAdvisor.java#L291-L320
