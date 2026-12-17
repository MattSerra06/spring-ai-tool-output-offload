# How agent harnesses handle large tool results

[Code guide](../README.md) · [Spring AI integration](spring-ai-integration.md) · [Retrieval examples](../../README.md#retrieval-tools)

A tool returns a manifest with the requested ticket halfway through it. Showing the first and last rows gives the model useful context, but neither excerpt includes the answer. Repeating the action may change the result or repeat a side effect. A useful retrieval design must preserve the original text and give the model a way to find the missing row.

The comparisons below use published source code and tests at the linked revisions. The Copilot CLI references come from GitHub's documentation. These are design observations. The [benchmarks](../benchmarks.md) measure this Spring AI starter.

## The choices in this starter

| Question | Decision |
| --- | --- |
| What stays in the conversation? | Inline text when both token budgets allow it. Otherwise a scoped reference with a head and tail preview when space permits. |
| What can the model access? | One saved result through two application callbacks. The server verifies the scope and expiry. No model-supplied path, shell command or SQL is needed. |
| How can it find a record? | Literal search for unknown positions, JSON Pointer for a known field, and reads by text offset. |
| What happens after a failed save? | The model gets a bounded notice with no usable reference. The original action may already have executed. |

The trade-off is visible in the [agent trials](../benchmarks.md#agent-benchmark-with-and-without-storage). Short results still incur the cost of the retrieval tool definitions. A search may add a model turn. Filtering at the source remains preferable when the tool already supports it.

## OpenClaw

OpenClaw [adjusts its budget][0] to the model's context window. It [keeps the ends of the text][1] and can save the result in a [private session directory][2] with [session-specific access and cleanup][3]. Its [read contract][4] includes a cursor within a line, [checks Unicode boundaries][5] and [budgets the continuation notice][6].

We adopted the scoped access and continuation ideas. The starter uses one zero-based text offset across the result, including a one-line JSON document. OpenClaw's [grep schema][7] supports several options, but its [archive documentation][8] specifically guarantees read access. Both of our retrieval tools accept the same saved reference.

## OpenCode

The [execution loop][9] checks [truncation metadata][10] before processing a result. Generic text crosses its limit at [2,000 lines or 50 KiB][11]. A successful [save][12] supplies an excerpt and path. [Failure tests][13] cover missing files and Unicode boundaries. The shell can [capture output][14] as it arrives, [read bounded ranges][15] and [split its preview][16] between the beginning and the end.

The [2,500-line example][17] makes the missing middle explicit. [Read][18] and [grep][21] can recover it. The [search command][22], [result limits][23] and [timeout][24] cap search work. [Long lines][25] can exceed a page, and [line-based pagination][26] or a [single excerpt per line][27] can hide other matches. The starter resumes at a character position and can return several hits from the same line.

OpenCode also [tests exit codes][19] and [preserves output references][20] across nested execution. Spring AI retains the original result ID, error flag and attributes when it replaces text.

## Hermes Agent

Hermes [checks both individual and combined output sizes][28]. At [the end of a tool batch][29] it can [replace the largest outputs first][30]. Its [recovery message][31] warns that the action may have already happened. It can [extract multiline text][32] and [preserve the end of command output][33]. Program execution has its own [output limits][34] and [cleanup policy][35].

This inspired the starter's [two token budgets](../../README.md#why-these-defaults). Three results of 3,000 tokens each fit individually but together exceed the default batch ceiling. Replacing just one can make room for the rest.

Hermes [reads by line][36], handles [oversized lines][37] and [paginates search by match count][38]. [Skipping earlier matches][39] can repeat work. The starter instead returns the first unexamined text position or the first omitted match.

## GitHub Copilot

Copilot in VS Code has a [configurable threshold][40] and [moves large outputs][41] to session resources. For JSON it can [save an indented document and schema][42] with a [retention period][43]. Its [file reader][44] and [workspace search][45] operate within the editor's environment.

The [Copilot CLI documentation][46] describes a preview and temporary file path, with [view and grep tools][47] and [search engine selection][48]. We kept the idea of inspecting a saved result later. A service running across multiple instances can use PostgreSQL and an opaque UUID. A JSON Pointer selects a field without creating a second schema file.

## Deep Agents

Deep Agents [estimates result size][57] and [decides when to move a result][58] into a backend. It [shows a preview][59] and [writes to the configured store][60]. It supports [literal search in saved outputs][72], [paged reads][73] and [windows around matches on long lines][74]. It also [excludes retrieval tools from offloading][75].

The starter likewise avoids recursively storing read and grep responses. If simultaneous pages exceed the batch budget, the processor can ask the model to request fewer pages at once.

## Other approaches

- **Pi** applies [output limits][49], uses a [sliding buffer][50] and [reports the saved output][51]. Its [streaming reader][69], [grep context][70] and [early termination][71] illustrate how to bound retrieval work.
- **Gemini CLI** [selects a strategy][52] using a [configured threshold][53] and [available context][54]. Options include a [temporary file][55] and [model-generated summary][56]. Our preview needs no additional inference.
- **OpenHands** sets [terminal limits][61] and can [archive output][62] while [retaining both ends][63].
- **Cline SDK** [executes foreground commands][64] and can [suggest more targeted commands][65] when output is truncated. A Spring tool may perform a non-repeatable business action, so the starter retrieves the saved text.
- **Codex** budgets [command output][66] and [serialized MCP results][67]. It also supports [separate storage for some hook output][68]. The starter measures serialized envelopes, including escaped characters and continuation fields.

## Why offsets and byte ranges matter

In `é😀FAILED … FAILED`, the first match starts at UTF-16 offset 3 and UTF-8 byte 6. A line number alone cannot distinguish the two matches. Pass the match's `offset` to `read_tool_result` for context. To continue searching, use `nextOffset` with the same query and JSON Pointer. A selection has its own offsets.

The Java scanner retains enough overlap to match across chunks. A request can reuse byte positions for raw reads. A JSON selection must be parsed again. A missing literal can require several scans even if the response is tiny.

For PostgreSQL, [the JDBC driver's binary stream][76] can materialize a complete value. The starter requests byte ranges for streaming reads. [PostgreSQL decompression][77] can make a late range expensive. See the [PostgreSQL guide](../postgresql.md) for native literal search, storage policies and measurements.

[0]: https://github.com/openclaw/openclaw/blob/31683992128440ada0a13290cbdc511d1783a9b5/src/agents/tool-result-limits.ts#L5-L41
[1]: https://github.com/openclaw/openclaw/blob/31683992128440ada0a13290cbdc511d1783a9b5/src/agents/embedded-agent-runner/tool-result-bound.ts#L205-L241
[2]: https://github.com/openclaw/openclaw/blob/31683992128440ada0a13290cbdc511d1783a9b5/src/agents/sessions/tools/private-temp-file.ts#L11-L40
[3]: https://github.com/openclaw/openclaw/blob/31683992128440ada0a13290cbdc511d1783a9b5/docs/tools/index.md#L233-L258
[4]: https://github.com/openclaw/openclaw/blob/31683992128440ada0a13290cbdc511d1783a9b5/src/agents/sessions/tools/tool-schemas.ts#L67-L99
[5]: https://github.com/openclaw/openclaw/blob/31683992128440ada0a13290cbdc511d1783a9b5/src/agents/sessions/tools/read.ts#L636-L648
[6]: https://github.com/openclaw/openclaw/blob/31683992128440ada0a13290cbdc511d1783a9b5/src/agents/agent-tools.read.ts#L265-L297
[7]: https://github.com/openclaw/openclaw/blob/31683992128440ada0a13290cbdc511d1783a9b5/src/agents/sessions/tools/tool-schemas.ts#L49-L57
[8]: https://github.com/openclaw/openclaw/blob/31683992128440ada0a13290cbdc511d1783a9b5/docs/tools/index.md#L246-L255
[9]: https://github.com/anomalyco/opencode/blob/b38527ecc12ee64e279e21dcc8af9fad1a2c258b/packages/core/src/session/runner/step.ts#L157-L184
[10]: https://github.com/anomalyco/opencode/blob/b38527ecc12ee64e279e21dcc8af9fad1a2c258b/packages/core/src/tool-output.ts#L83-L99
[11]: https://github.com/anomalyco/opencode/blob/b38527ecc12ee64e279e21dcc8af9fad1a2c258b/packages/core/src/tool-output.ts#L13-L18
[12]: https://github.com/anomalyco/opencode/blob/b38527ecc12ee64e279e21dcc8af9fad1a2c258b/packages/core/src/tool-output.ts#L96-L151
[13]: https://github.com/anomalyco/opencode/blob/b38527ecc12ee64e279e21dcc8af9fad1a2c258b/packages/core/test/tool-output.test.ts#L53-L147
[14]: https://github.com/anomalyco/opencode/blob/b38527ecc12ee64e279e21dcc8af9fad1a2c258b/packages/core/src/shell.ts#L145-L149
[15]: https://github.com/anomalyco/opencode/blob/b38527ecc12ee64e279e21dcc8af9fad1a2c258b/packages/core/src/shell.ts#L877-L955
[16]: https://github.com/anomalyco/opencode/blob/b38527ecc12ee64e279e21dcc8af9fad1a2c258b/packages/core/src/shell.ts#L1290-L1312
[17]: https://github.com/anomalyco/opencode/blob/b38527ecc12ee64e279e21dcc8af9fad1a2c258b/packages/core/test/tool-shell.test.ts#L2726-L2740
[18]: https://github.com/anomalyco/opencode/blob/b38527ecc12ee64e279e21dcc8af9fad1a2c258b/packages/core/src/tool/plugin/read.ts#L19-L44
[19]: https://github.com/anomalyco/opencode/blob/b38527ecc12ee64e279e21dcc8af9fad1a2c258b/packages/core/test/tool-shell.test.ts#L1049-L1084
[20]: https://github.com/anomalyco/opencode/blob/b38527ecc12ee64e279e21dcc8af9fad1a2c258b/packages/core/src/codemode/job.ts#L98-L119
[21]: https://github.com/anomalyco/opencode/blob/b38527ecc12ee64e279e21dcc8af9fad1a2c258b/packages/core/src/tool/plugin/grep.ts#L19-L75
[22]: https://github.com/anomalyco/opencode/blob/b38527ecc12ee64e279e21dcc8af9fad1a2c258b/packages/core/src/tool/plugin/grep.ts#L119-L133
[23]: https://github.com/anomalyco/opencode/blob/b38527ecc12ee64e279e21dcc8af9fad1a2c258b/packages/core/src/filesystem.ts#L68-L69
[24]: https://github.com/anomalyco/opencode/blob/b38527ecc12ee64e279e21dcc8af9fad1a2c258b/packages/core/src/tool/search.ts#L21-L34
[25]: https://github.com/anomalyco/opencode/blob/b38527ecc12ee64e279e21dcc8af9fad1a2c258b/packages/core/src/tool/read-filesystem.ts#L12-L20
[26]: https://github.com/anomalyco/opencode/blob/b38527ecc12ee64e279e21dcc8af9fad1a2c258b/packages/core/src/tool/read-filesystem.ts#L227-L256
[27]: https://github.com/anomalyco/opencode/blob/b38527ecc12ee64e279e21dcc8af9fad1a2c258b/packages/core/src/ripgrep.ts#L48-L71
[28]: https://github.com/NousResearch/hermes-agent/blob/c9275faaf9c33fcfcba3928d177b7b2cf5756705/tools/results.py#L54-L159
[29]: https://github.com/NousResearch/hermes-agent/blob/c9275faaf9c33fcfcba3928d177b7b2cf5756705/agent/tool_executor.py#L1235-L1247
[30]: https://github.com/NousResearch/hermes-agent/blob/c9275faaf9c33fcfcba3928d177b7b2cf5756705/tools/results.py#L1085-L1121
[31]: https://github.com/NousResearch/hermes-agent/blob/c9275faaf9c33fcfcba3928d177b7b2cf5756705/tools/results.py#L953-L1033
[32]: https://github.com/NousResearch/hermes-agent/blob/c9275faaf9c33fcfcba3928d177b7b2cf5756705/tools/results.py#L779-L839
[33]: https://github.com/NousResearch/hermes-agent/blob/c9275faaf9c33fcfcba3928d177b7b2cf5756705/tools/results.py#L882-L909
[34]: https://github.com/NousResearch/hermes-agent/blob/c9275faaf9c33fcfcba3928d177b7b2cf5756705/tools/code_execution_tool.py#L48-L107
[35]: https://github.com/NousResearch/hermes-agent/blob/c9275faaf9c33fcfcba3928d177b7b2cf5756705/tools/results.py#L346-L388
[36]: https://github.com/NousResearch/hermes-agent/blob/c9275faaf9c33fcfcba3928d177b7b2cf5756705/tools/builtin/files/tool.py#L1363-L1370
[37]: https://github.com/NousResearch/hermes-agent/blob/c9275faaf9c33fcfcba3928d177b7b2cf5756705/tools/builtin/files/tool.py#L104-L122
[38]: https://github.com/NousResearch/hermes-agent/blob/c9275faaf9c33fcfcba3928d177b7b2cf5756705/tools/builtin/files/tool.py#L1482-L1498
[39]: https://github.com/NousResearch/hermes-agent/blob/c9275faaf9c33fcfcba3928d177b7b2cf5756705/tools/builtin/files/search.py#L1409-L1472
[40]: https://github.com/microsoft/vscode/blob/18259c169470f169cbd4e7cfa9d31d9418ae754e/extensions/copilot/src/platform/configuration/common/configurationService.ts#L800-L810
[41]: https://github.com/microsoft/vscode/blob/18259c169470f169cbd4e7cfa9d31d9418ae754e/extensions/copilot/src/extension/prompts/node/panel/toolCalling.tsx#L963-L1029
[42]: https://github.com/microsoft/vscode/blob/18259c169470f169cbd4e7cfa9d31d9418ae754e/extensions/copilot/src/extension/prompts/node/chatDiskSessionResourcesImpl.ts#L16-L98
[43]: https://github.com/microsoft/vscode/blob/18259c169470f169cbd4e7cfa9d31d9418ae754e/extensions/copilot/src/extension/prompts/node/chatDiskSessionResourcesImpl.ts#L209-L239
[44]: https://github.com/microsoft/vscode/blob/18259c169470f169cbd4e7cfa9d31d9418ae754e/extensions/copilot/src/extension/tools/node/readFileTool.tsx#L44-L65
[45]: https://github.com/microsoft/vscode/blob/18259c169470f169cbd4e7cfa9d31d9418ae754e/extensions/copilot/src/extension/tools/node/findTextInFilesTool.tsx#L102-L139
[46]: https://github.com/github/docs/blob/156b3293312520709c31a95089c2da3d5a5e02d4/content/copilot/concepts/prompting-and-context/context-management.md#L73-L75
[47]: https://github.com/github/docs/blob/156b3293312520709c31a95089c2da3d5a5e02d4/content/copilot/reference/copilot-cli-reference/cli-command-reference.md#L887-L912
[48]: https://github.com/github/docs/blob/156b3293312520709c31a95089c2da3d5a5e02d4/content/copilot/reference/copilot-cli-reference/cli-command-reference.md#L985-L987
[49]: https://github.com/earendil-works/pi/blob/d2d40697eddf44a1a7dffa1aa95be5d739846aff/packages/coding-agent/src/core/tools/truncate.ts#L11-L13
[50]: https://github.com/earendil-works/pi/blob/d2d40697eddf44a1a7dffa1aa95be5d739846aff/packages/coding-agent/src/core/tools/output-accumulator.ts#L29-L117
[51]: https://github.com/earendil-works/pi/blob/d2d40697eddf44a1a7dffa1aa95be5d739846aff/packages/coding-agent/src/core/tools/bash.ts#L383-L404
[52]: https://github.com/google-gemini/gemini-cli/blob/a637190d501a37d2d25982944c2454512a9c1fee/packages/core/src/scheduler/tool-executor.ts#L211-L268
[53]: https://github.com/google-gemini/gemini-cli/blob/a637190d501a37d2d25982944c2454512a9c1fee/packages/core/src/config/config.ts#L485-L489
[54]: https://github.com/google-gemini/gemini-cli/blob/a637190d501a37d2d25982944c2454512a9c1fee/packages/core/src/config/config.ts#L3898-L3905
[55]: https://github.com/google-gemini/gemini-cli/blob/a637190d501a37d2d25982944c2454512a9c1fee/packages/core/src/utils/fileUtils.ts#L814-L864
[56]: https://github.com/google-gemini/gemini-cli/blob/a637190d501a37d2d25982944c2454512a9c1fee/packages/core/src/context/toolDistillationService.ts#L116-L176
[57]: https://github.com/langchain-ai/deepagents/blob/fb2daa7fa344423e0004c77a1bbb2ab1ee55a19f/libs/deepagents/deepagents/middleware/filesystem.py#L2018-L2027
[58]: https://github.com/langchain-ai/deepagents/blob/fb2daa7fa344423e0004c77a1bbb2ab1ee55a19f/libs/deepagents/deepagents/middleware/filesystem.py#L3700-L3718
[59]: https://github.com/langchain-ai/deepagents/blob/fb2daa7fa344423e0004c77a1bbb2ab1ee55a19f/libs/deepagents/deepagents/middleware/_message_eviction.py#L115-L157
[60]: https://github.com/langchain-ai/deepagents/blob/fb2daa7fa344423e0004c77a1bbb2ab1ee55a19f/libs/deepagents/deepagents/middleware/_message_eviction.py#L260-L279
[61]: https://github.com/OpenHands/software-agent-sdk/blob/9df2299e7174e7cd527bfb5e42c96ee18d3a0584/openhands-tools/openhands/tools/terminal/constants.py#L16-L20
[62]: https://github.com/OpenHands/software-agent-sdk/blob/9df2299e7174e7cd527bfb5e42c96ee18d3a0584/openhands-tools/openhands/tools/terminal/definition.py#L190-L200
[63]: https://github.com/OpenHands/software-agent-sdk/blob/9df2299e7174e7cd527bfb5e42c96ee18d3a0584/openhands-sdk/openhands/sdk/utils/truncate.py#L28-L118
[64]: https://github.com/cline/cline/blob/df56020eed56a6f375e39f04746968d41d0b4df6/sdk/packages/core/src/extensions/tools/executors/bash.ts#L984-L1025
[65]: https://github.com/cline/cline/blob/df56020eed56a6f375e39f04746968d41d0b4df6/sdk/packages/core/src/extensions/tools/executors/output-limits.ts#L19-L40
[66]: https://github.com/openai/codex/blob/d93ebb4c1bdbf599cbd047b587cb7abfc7e51c69/codex-rs/core/src/tools/mod.rs#L106-L143
[67]: https://github.com/openai/codex/blob/d93ebb4c1bdbf599cbd047b587cb7abfc7e51c69/codex-rs/utils/output-truncation/src/lib.rs#L86-L162
[68]: https://github.com/openai/codex/blob/d93ebb4c1bdbf599cbd047b587cb7abfc7e51c69/codex-rs/hooks/src/output_spill.rs#L60-L92
[69]: https://github.com/earendil-works/pi/blob/d2d40697eddf44a1a7dffa1aa95be5d739846aff/packages/coding-agent/src/core/tools/read.ts#L141-L151
[70]: https://github.com/earendil-works/pi/blob/d2d40697eddf44a1a7dffa1aa95be5d739846aff/packages/coding-agent/src/core/tools/grep.ts#L186-L207
[71]: https://github.com/earendil-works/pi/blob/d2d40697eddf44a1a7dffa1aa95be5d739846aff/packages/coding-agent/src/core/tools/grep.ts#L283-L306
[72]: https://github.com/langchain-ai/deepagents/blob/fb2daa7fa344423e0004c77a1bbb2ab1ee55a19f/libs/deepagents/deepagents/middleware/filesystem.py#L1687-L1692
[73]: https://github.com/langchain-ai/deepagents/blob/fb2daa7fa344423e0004c77a1bbb2ab1ee55a19f/libs/deepagents/deepagents/middleware/filesystem.py#L1484-L1496
[74]: https://github.com/langchain-ai/deepagents/blob/fb2daa7fa344423e0004c77a1bbb2ab1ee55a19f/libs/deepagents/deepagents/middleware/filesystem.py#L894-L916
[75]: https://github.com/langchain-ai/deepagents/blob/fb2daa7fa344423e0004c77a1bbb2ab1ee55a19f/libs/deepagents/deepagents/middleware/filesystem.py#L1858-L1882
[76]: https://github.com/pgjdbc/pgjdbc/blob/49f22f9e262427865cb4c3575e7ac8c1e8141a90/pgjdbc/src/main/java/org/postgresql/jdbc/PgResultSet.java#L3045-L3062
[77]: https://github.com/postgres/postgres/blob/6f2ea595240d450a0fb594b6c49ae4e5bd5e7e36/src/backend/access/common/detoast.c#L245-L313
