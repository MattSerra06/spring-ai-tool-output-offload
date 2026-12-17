# Spring AI Tool Result Store documentation

[Install a starter](../README.md#quick-start) · [Configure budgets](../README.md#configuration) · [Use read and grep](../README.md#retrieval-tools) · [Build and test](../README.md#build-and-test)

## Guides

- [Spring AI integration](design/spring-ai-integration.md) explains how the advisor, tool manager, MCP callbacks and Spring Boot auto-configuration work together.
- [Agent harnesses](design/agent-harnesses.md) compares ten implementations and explains the choices behind scoped references, previews and retrieval.
- [PostgreSQL operations](postgresql.md) covers migrations, privileges, storage, search, expiry and pool diagnostics.
- [Token counting](token-counting.md) describes the estimator and its memory limits.
- [Benchmarks](benchmarks.md) reports token usage, estimated cost, latency, accuracy and database load.

## Code guide

Start with [ManualWiringTests](../spring-ai-tool-result-store/src/test/java/example/ManualWiringTests.java) to see the smallest working client. For a full application, follow [ChatClientIntegrationTests](../spring-ai-autoconfigure-tool-result-store/src/test/java/io/github/mattserra06/ai/toolresult/autoconfigure/ChatClientIntegrationTests.java) from the initial prompt to a second tool call that retrieves stored text. The same integration handles ordinary calls and streaming.

The [before and after comparison](../README.md#what-the-model-sees) shows the messages that cross the model boundary. The [design choices](../README.md#design-choices) explain which ideas from other agents carry over to a shared Spring application.

## Follow one tool result

Suppose an order tool returns a 30,000-token delivery manifest. The model needs one tracking code near the end. With the default limits, the flow looks like this.

```mermaid
sequenceDiagram
    participant Model
    participant Loop as Spring AI tool loop
    participant Tool as Order service
    participant Store as Result store
    Model->>Loop: Request manifest
    Loop->>Tool: Execute once
    Tool-->>Loop: Complete text
    Loop->>Store: Save scoped text and expiry
    Loop-->>Model: Reference and preview
    Model->>Loop: grep_tool_result(ref, ticket)
    Loop->>Store: Search by scoped key
    Store-->>Loop: Matching excerpts
    Loop-->>Model: Matches with offsets
    opt More context needed
        Model->>Loop: read_tool_result(ref, offset)
        Loop->>Store: Read a byte range
        Store-->>Loop: UTF-8 bytes
        Loop-->>Model: Page with optional nextOffset
    end
```

### 1. Prepare the client

[JdbcToolResultStoreAutoConfiguration](../spring-ai-autoconfigure-tool-result-store/src/main/java/io/github/mattserra06/ai/toolresult/autoconfigure/JdbcToolResultStoreAutoConfiguration.java) checks for a suitable data source and the JDBC module. It initializes the schema according to Boot's policy. [ToolResultStoreAutoConfiguration](../spring-ai-autoconfigure-tool-result-store/src/main/java/io/github/mattserra06/ai/toolresult/autoconfigure/ToolResultStoreAutoConfiguration.java) supplies file storage when appropriate, builds the processor and schedules cleanup. A user-provided [ToolResultStore](../spring-ai-tool-result-store/src/main/java/io/github/mattserra06/ai/toolresult/ToolResultStore.java) takes precedence.

[ToolResultAdvisor](../spring-ai-tool-result-store/src/main/java/io/github/mattserra06/ai/toolresult/ToolResultAdvisor.java) prepares a copy of the tool options before Spring AI captures them. Every call or stream subscription gets two callbacks and a server-controlled scope. The callbacks remain available throughout that loop, including when a result stays inline. A custom tool advisor builder, including Spring AI Tool Search, takes precedence over auto-configuration. See [integration boundaries](../README.md#boundaries).

### 2. Execute and budget the batch

[ToolResultStoringManager](../spring-ai-tool-result-store/src/main/java/io/github/mattserra06/ai/toolresult/ToolResultStoringManager.java) delegates execution and confirmation decisions to the existing Spring AI manager. [ToolResultProcessor](../spring-ai-tool-result-store/src/main/java/io/github/mattserra06/ai/toolresult/ToolResultProcessor.java) looks at the last tool response. Direct returns bypass processing. For a message going back to the model, follow these methods in order.

| Method | Responsibility |
| --- | --- |
| `measureBatch` | Record each single text part's original position and token estimate. Separate oversized results, other action results and repeatable retrieval pages. |
| `reserveReferences` | Account for compact references to oversized results. Keep their UUIDs so that the measured and emitted references agree. |
| `reducePages` | If necessary, ask for fewer simultaneous reads. The processor then calls `reserveReferences` for remaining action results, largest first, until the batch fits. |
| `storeResults` | Save only after the plan fits. A failed write produces a bounded notice with no usable reference. Preserve later results if the notice frees enough space. |
| `applyPreviews` | Share spare tokens across previews. Restore each replacement at its original index and retain message metadata. |

[ToolResultLimits](../spring-ai-tool-result-store/src/main/java/io/github/mattserra06/ai/toolresult/ToolResultLimits.java) defines the ceilings. [ToolResultTokenCounter](../spring-ai-tool-result-store/src/main/java/io/github/mattserra06/ai/toolresult/ToolResultTokenCounter.java) can stop after a counted prefix exceeds the threshold. [ToolResultText](../spring-ai-tool-result-store/src/main/java/io/github/mattserra06/ai/toolresult/ToolResultText.java) measures the actual JSON envelopes, including escaped characters. If even the compact references cannot fit, the processor fails before writing. Business tools have already executed at this point. Retrying the whole action could repeat side effects.

### 3. Resolve the reference

[ToolResultScopeResolver](../spring-ai-tool-result-store/src/main/java/io/github/mattserra06/ai/toolresult/ToolResultScopeResolver.java) selects the authorized scope. [ToolResultKey](../spring-ai-tool-result-store/src/main/java/io/github/mattserra06/ai/toolresult/ToolResultKey.java) derives the storage key from that scope and a random UUID. A reference alone grants no access. For cross-turn use, authenticate and authorize each new request before passing a stable scope in [advisor parameters](../README.md#isolation-and-failure-handling).

[ReadToolResultCallback](../spring-ai-tool-result-store/src/main/java/io/github/mattserra06/ai/toolresult/ReadToolResultCallback.java) validates arguments for both read and grep. [GrepToolResultCallback](../spring-ai-tool-result-store/src/main/java/io/github/mattserra06/ai/toolresult/GrepToolResultCallback.java) supplies the search tool definition and delegates to the same reader. [ToolResultCheckpoints](../spring-ai-tool-result-store/src/main/java/io/github/mattserra06/ai/toolresult/ToolResultCheckpoints.java) keeps up to 256 byte positions and 256 length hints per reader. Parallel callbacks publish hints through atomic arrays without locking the reader or storing result text. An evicted or pending hint can cause a longer scan. Every lookup still goes through the store and checks expiry.

| Model request | Path through the code |
| --- | --- |
| Read at a known position | `readPage` fetches a bounded UTF-8 byte range. |
| Read at an arbitrary position | After a native search confirms ASCII, `scanRaw` seeks directly by byte offset. Otherwise it starts from the closest earlier checkpoint. [ToolResultScanner](../spring-ai-tool-result-store/src/main/java/io/github/mattserra06/ai/toolresult/ToolResultScanner.java) tracks UTF-16 offsets and UTF-8 byte positions separately. |
| Search raw text | [ToolResultSearch](../spring-ai-tool-result-store/src/main/java/io/github/mattserra06/ai/toolresult/ToolResultSearch.java) tries [SearchableToolResultStore](../spring-ai-tool-result-store/src/main/java/io/github/mattserra06/ai/toolresult/SearchableToolResultStore.java) when the original length is known. A declined search resumes with the scanner. Both paths apply the same response budget. |
| Select a JSON Pointer | `readSelection` validates the document. The request keeps up to eight UTF-8 byte positions indexed by scoped key and pointer. The oldest entry is replaced on insertion. A repeat lookup reopens the immutable result at that position and parses the string, object or array again. Numeric, boolean and null selections always use the full parser. Selection offsets remain independent of raw text checkpoints. |

[GrepContext](../spring-ai-tool-result-store/src/main/java/io/github/mattserra06/ai/toolresult/GrepContext.java) applies the same bounded line selection to streaming and native hits. The scanner retains a prefix across buffer refills. A resumed search positions the stream early enough to include preceding lines but only checks for matches starting at the requested offset. The returned `contentOffset` can therefore precede the search offset. The scanner records the UTF-8 position of the final excerpt after fitting it to the token budget.

With `group=true` and line context, the renderer sorts excerpts by starting position, combines overlaps and returns the sorted hit offsets for each group. It measures the serialized page after grouping. If the page is too large, it retries with fewer hits and resumes at the first omitted hit. A group can therefore split across pages. See the [response example](../README.md#group-nearby-matches).

Line boundaries use LF and CRLF. If the bounded window contains no LF, the renderer also recognizes JSON newline escapes (`\n`) for serialized tool strings. This is a heuristic. A literal backslash followed by `n` in single-line plain text may look like a break. The renderer preserves source characters and offsets. Selecting a JSON string with `pointer` decodes it before searching.

Resume at `nextOffset` with the same query, pointer, line counts and `group` setting. For more text around a match, call read with the match offset and omit the query. A page reduced to fit its token limit resumes at the first omitted match. See [request and response examples](../README.md#find-a-match-and-read-its-context).

### 4. Store and expire the text

[FileSystemToolResultStore](../spring-ai-tool-result-store/src/main/java/io/github/mattserra06/ai/toolresult/FileSystemToolResultStore.java) writes a temporary file with an expiry header and publishes it with an atomic move. [JdbcToolResultStore](../spring-ai-tool-result-store-jdbc/src/main/java/io/github/mattserra06/ai/toolresult/jdbc/JdbcToolResultStore.java) uses a binary column and bounded range queries. [PostgreSqlToolResultSearch](../spring-ai-tool-result-store-jdbc/src/main/java/io/github/mattserra06/ai/toolresult/jdbc/PostgreSqlToolResultSearch.java) isolates the database-specific SQL. A surrounding Spring transaction controls the outcome of JDBC writes, including rollback.

For a new backend, implement [ToolResultStore](../spring-ai-tool-result-store/src/main/java/io/github/mattserra06/ai/toolresult/ToolResultStore.java) with immutable UTF-8 results and concurrent reads. Override `read` and `openStream` to avoid loading the complete value. Treat expired keys as missing on every access. Schedule `deleteExpired` yourself outside Boot. Native search is optional. Its empty optional requests streaming fallback, while a present empty list means the search completed without a hit.

## Verify a change

Run [the Maven build](../README.md#build-and-test) with an isolated PostgreSQL database for full coverage. The deterministic suite needs no provider key.

| Change | Tests to start with |
| --- | --- |
| Budget, preview or storage failure | [ToolResultProcessorTests](../spring-ai-tool-result-store/src/test/java/io/github/mattserra06/ai/toolresult/ToolResultProcessorTests.java) and [ToolResultTokenCounterTests](../spring-ai-tool-result-store/src/test/java/io/github/mattserra06/ai/toolresult/ToolResultTokenCounterTests.java) |
| Offset, Unicode, JSON selection or pagination | [ReadToolResultCallbackTests](../spring-ai-tool-result-store/src/test/java/io/github/mattserra06/ai/toolresult/ReadToolResultCallbackTests.java) and [ToolResultSearchTests](../spring-ai-tool-result-store/src/test/java/io/github/mattserra06/ai/toolresult/ToolResultSearchTests.java) |
| Search parity and database fallback | [SearchableToolResultStoreTests](../spring-ai-tool-result-store/src/test/java/io/github/mattserra06/ai/toolresult/SearchableToolResultStoreTests.java) and [PostgreSqlToolResultSearchTests](../spring-ai-tool-result-store-jdbc/src/test/java/io/github/mattserra06/ai/toolresult/jdbc/PostgreSqlToolResultSearchTests.java) |
| A complete client call using PostgreSQL search followed by a byte-range read | [PostgreSqlRetrievalTests](../spring-ai-tool-result-store-jdbc/src/test/java/io/github/mattserra06/ai/toolresult/jdbc/PostgreSqlRetrievalTests.java) |
| Transactions, cleanup or file permissions | [JdbcToolResultStoreTests](../spring-ai-tool-result-store-jdbc/src/test/java/io/github/mattserra06/ai/toolresult/jdbc/JdbcToolResultStoreTests.java) and [FileSystemToolResultStoreTests](../spring-ai-tool-result-store/src/test/java/io/github/mattserra06/ai/toolresult/FileSystemToolResultStoreTests.java) |
| Advisor ordering, scope or tool confirmation | [ToolResultStoreAutoConfigurationTests](../spring-ai-autoconfigure-tool-result-store/src/test/java/io/github/mattserra06/ai/toolresult/autoconfigure/ToolResultStoreAutoConfigurationTests.java) and [ChatClientIntegrationTests](../spring-ai-autoconfigure-tool-result-store/src/test/java/io/github/mattserra06/ai/toolresult/autoconfigure/ChatClientIntegrationTests.java) |
| MCP transport | [McpToolResultIntegrationTests](../spring-ai-autoconfigure-tool-result-store/src/test/java/io/github/mattserra06/ai/toolresult/autoconfigure/McpToolResultIntegrationTests.java) |

[ToolResultMetrics](../spring-ai-tool-result-store/src/main/java/io/github/mattserra06/ai/toolresult/ToolResultMetrics.java) records the [processor meters](../README.md#metrics). Compare them with pool wait and database timings under load. For agent cost, use per-turn provider usage, since a shorter tool result can still require additional model calls.
