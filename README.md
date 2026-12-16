# Spring AI Tool Result Store

Keep large tool results out of a model's context while letting it retrieve the original data. The starter works with Spring AI's standard `ChatClient` loop, including Java tools, functions and MCP callbacks. It supports both `call()` and `stream()`.

For example, a tool returns a 30,000-token JSON document. The model receives a short preview, a reference and two retrieval tools. It can fetch the matching record without calling the original tool again. Small results pass through unchanged when the batch fits.

**Compatibility** · Java 21+ · Spring AI 2.1.0 · Spring Boot 4.2.0

[Architecture en français](docs/architecture-spring-ai-2.1.md) · [Research on agent implementations](research/agent-tool-outputs.md) · [Agent benchmarks](#agent-benchmark-with-and-without-storage)

## Quick start

This is an independent library. Build the snapshot from this checkout once to make it available in your local Maven repository.

```sh
sh mvnw clean install
```

On Windows use `.\mvnw.cmd clean install`. In an existing Spring AI application with a chat model, choose **one** starter.

### Local files

```xml
<dependency>
    <groupId>io.github.mattserra06</groupId>
    <artifactId>spring-ai-starter-tool-result-store</artifactId>
    <version>0.1.0-SNAPSHOT</version>
</dependency>
```

No configuration is required. Files are created on demand under `~/.spring-ai/tool-results`. Use a private, writable directory on a filesystem that supports atomic moves.

### PostgreSQL with JDBC

```xml
<dependency>
    <groupId>io.github.mattserra06</groupId>
    <artifactId>spring-ai-starter-tool-result-store-jdbc</artifactId>
    <version>0.1.0-SNAPSHOT</version>
</dependency>
<dependency>
    <groupId>org.postgresql</groupId>
    <artifactId>postgresql</artifactId>
    <scope>runtime</scope>
</dependency>
```

The JDBC starter uses the application's single or primary `DataSource`. Omit the driver declaration if your application already has it. With an existing PostgreSQL connection, these are the only settings needed to require JDBC and initialize its table.

```yaml
spring:
  ai:
    tool-result-store:
      type: jdbc
      jdbc:
        initialize-schema: always
```

For Flyway or Liquibase, apply [schema.sql](spring-ai-tool-result-store-jdbc/src/main/resources/io/github/mattserra06/ai/toolresult/jdbc/schema.sql) followed by [postgresql.sql](spring-ai-tool-result-store-jdbc/src/main/resources/io/github/mattserra06/ai/toolresult/jdbc/postgresql.sql) in a migration. Set `spring.ai.tool-result-store.jdbc.initialize-schema` to `never`. The default `embedded` creates the table on H2 only among the tested databases. The application needs SELECT, INSERT and DELETE on `AI_TOOL_RESULT`. Automatic initialization also needs DDL privileges and fails on SQL errors by default. JDBC writes participate in an existing Spring transaction. Rolling it back invalidates new references. Savepoints isolate ordinary SQL errors from the caller.

The bundled PostgreSQL initializer sets `CONTENT` to `STORAGE EXTERNAL`. This lets PostgreSQL fetch ranges from out-of-line `bytea` values without repeatedly decompressing the prefix. Plan for more disk use on compressible data. The change needs table ownership and an exclusive lock the first time. It does not rewrite existing values. The second script is optional for correctness if you manage storage yourself. Prefer migrations and a separate, least-privileged runtime role in production.

### Use the existing ChatClient

Inject Spring Boot's `ChatClient.Builder` and register tools as usual. Here `orderTools` is an application bean with `@Tool` methods and `mcpTools` is a Spring AI `ToolCallbackProvider`.

```java
ChatClient client = builder.build();

String answer = client.prompt()
    .user("Which orders have a failed payment?")
    .tools(orderTools, mcpTools)
    .call()
    .content();
```

On requests with tools, the starter reserves two names. A conflicting tool fails the request before execution.

- `grep_tool_result` locates literal matches in one saved result.
- `read_tool_result` reads a page starting at a match or any valid offset.

Both run inside the application. Neither needs filesystem or database credentials from the model.

## What the model sees

A shortened example of a stored result follows.

```json
{
  "truncated": true,
  "estimatedTokens": 30000,
  "ref": "ac1a9c24-24b0-4077-a617-9096db4c5f49",
  "read": "read_tool_result",
  "grep": "grep_tool_result",
  "preview": "{\"structuredContent\":{\"orders\":[{\"id\":1 … \"id\":5000}]}}"
}
```

When the built-in estimator stops after a prefix, the preview reports `estimatedTokensAtLeast` and `countedChars` (UTF-16 units) instead of `estimatedTokens`. The bound applies to the windowed estimate. Storage still contains the original result. With a tight batch budget, a compact response may contain only `ref` and `read`. Both tools accept that reference.

### Find a match and read its context

For a modern MCP result containing `structuredContent.orders`, the model can call `grep_tool_result` with these arguments.

```json
{
  "ref": "ac1a9c24-24b0-4077-a617-9096db4c5f49",
  "pointer": "/structuredContent/orders",
  "query": "FAILED"
}
```

A shortened response might look like this.

```json
{
  "matches": [
    {"offset": 280, "content": "FAILED payment for order 17…"},
    {"offset": 910, "content": "FAILED payment for order 42…"}
  ],
  "nextOffset": 1200
}
```

To inspect the second match, call `read_tool_result` with its `offset` and the same selection.

```json
{
  "ref": "ac1a9c24-24b0-4077-a617-9096db4c5f49",
  "pointer": "/structuredContent/orders",
  "offset": 910
}
```

| Argument | Meaning |
| --- | --- |
| `ref` | Required opaque UUID, valid only within the authorized scope and lifetime. |
| `pointer` | Optional JSON Pointer up to 4,096 UTF-16 units. For example, `/0/text` selects the first classic MCP text block. Strings are unescaped. Objects and arrays are serialized as compact JSON. Omit for raw text. |
| `query` | Case-sensitive literal of 1–1,024 UTF-16 units. Required for grep. On read it locates the first match. An empty read query disables search. No regular expressions or shell expansion. |
| `offset` | Zero-based UTF-16 position in the selected text. Defaults to zero. Use offsets returned by the tools to avoid splitting a Unicode character. |

**Continue a search.** Grep returns up to 20 non-overlapping matches per page, with excerpts starting at each match and limited to 96 UTF-16 units. The token budget can reduce either limit. Repeat with the same `query`, `pointer` and the search response’s `nextOffset`, even when `matches` is empty. Stop when `nextOffset` is absent.

**Continue reading.** A read page contains `offset`, `content` and an optional `nextOffset`. Keep the same pointer and omit the query once you have content. A read with a query may return only `nextOffset` if it reaches the scan limit before finding a match. Repeat the query at that offset. A final miss returns `{"error":"No match"}`. Pages can split JSON syntax.

## Configuration

All properties below are optional. The limits are estimates of **tokens in the model-visible tool text**, including JSON escaping and reference metadata. They do not include the rest of the prompt or provider-specific framing.

```yaml
spring:
  ai:
    tool-result-store:
      enabled: true
      type: auto
      max-result-tokens: 4096
      max-batch-tokens: 8192
      preview-tokens: 128
      page-tokens: 2048
      max-scan-chars: 1048576
      time-to-live: 1h
      cleanup-interval: 10m
      # directory: /var/lib/my-app/tool-results
```

- **Individual and batch limits.** A batch contains every tool response to one assistant message. The processor stores results over the individual limit first. If the batch is still too large, it reduces repeatable read and grep pages before storing other results, largest first. When only the individual ceiling is overridden, the default page size shrinks to fit it and the batch ceiling grows if necessary. Explicit page and preview limits must be between 128 and the individual ceiling. The batch ceiling must accommodate one result.
- **Preview and page size.** The 128-token preview budget includes the reference, retrieval tool names and JSON metadata. The starter can return just a reference when space is tight. Set `spring.ai.tool-result-store.preview-tokens=512` for the previous behavior. The separate `page-tokens` budget defaults to 2,048. Try 256 for short lookups and measure how often the model requests a second page.
- **Counting.** Spring AI's `JTokkitTokenCountEstimator` uses CL100K_BASE by default. Supply a `TokenCountEstimator` bean to match your provider. The built-in estimator counts long inputs in Unicode-safe windows of 32,768 UTF-16 units. It stops once the running count exceeds the individual limit. Custom estimators still receive the complete result. This bounds tokenizer memory and can change the estimate slightly at window boundaries. See [measurements and reproduction steps](docs/token-counting.md).
- **Search.** `max-scan-chars` must be positive. It bounds candidate start positions in UTF-16 units per literal search, including read queries. It excludes initial positioning, JSON selection, buffered lookahead and the returned page. `page-tokens` applies to both tools, including JSON escaping.
- **Opt out.** Set `enabled` to `false` to disable this auto-configuration. Use `type: file` to require local storage even with a data source.
- **Store selection.** `auto` picks JDBC when the JDBC module and a single or primary data source are present, otherwise local files. Explicit `jdbc` fails fast when the required infrastructure is missing. A custom `ToolResultStore` bean takes precedence.
- **Lifetime.** Expired results are immediately unreadable. A background task removes them after singleton initialization and then waits `cleanup-interval` between sweeps. Reads do not extend their lifetime.

## Isolation and failure handling

Each request gets a fresh access scope by default, including all model iterations in that request. A later request cannot read the reference just because it has the UUID. To share results across turns, supply a `ToolResultScopeResolver` bean deriving a stable scope from the authenticated user, tenant and an authorized conversation. The example assumes that the server populated the advisor context after checking access.

```java
@Bean
ToolResultScopeResolver toolResultScopeResolver() {
    return request -> (String) request.context().get("authorizedToolResultScope");
}
```

Use a server-generated scope with an unambiguous representation. Recheck access on every request. Never accept scope values from tool arguments. A later request still needs tools registered for the advisor to install the callbacks. Keep the store private. Contents are saved as plain UTF-8 data. Apply storage permissions, encryption and retention appropriate to your data. Spring AI observations may see original results before storage.

If a write fails, the model receives a bounded notice marked `recoverable: false`, with a preview when space permits. Overly large parallel reads may receive a request to read fewer pages. If the batch cannot fit even after reduction, the processor fails explicitly. Tools may already have run, so avoid automatically retrying actions.

## Manual wiring

When building a client without Spring Boot, use the core artifact `spring-ai-tool-result-store`. This example uses a Spring AI `ChatModel model` and an application-owned directory.

```java
var store = new FileSystemToolResultStore(Path.of("private-tool-results"));
var processor = new ToolResultProcessor(store, new JTokkitTokenCountEstimator(),
        ToolResultLimits.defaults());
var advisor = ToolResultAdvisor.builder(processor).build();
ChatClient client = ChatClient.builder(model).defaultAdvisors(advisor).build();
```

Use `ToolResultAdvisor.builder(processor).toolCallingManager(manager)` to keep an existing manager. Pass the processor explicitly. The deprecated no-argument `builder()` throws an exception. See the [executable example](spring-ai-tool-result-store/src/test/java/example/ManualWiringTests.java). Schedule `store.deleteExpired()` yourself when running outside Boot. The library's classes are in `io.github.mattserra06.ai.toolresult` and the JDBC implementation is in its `jdbc` subpackage.

## Storage and performance

File storage writes the expiry header and encodes the text incrementally in UTF-8 before publishing the file atomically. JDBC encodes the string before requesting a connection and binds a binary stream of known length. This avoids an additional copy in the PostgreSQL driver. Both stores still receive the complete tool result as a Java string.

| Operation | Cost |
| --- | --- |
| First raw page, next page or match on the last raw grep page | One bounded file read or SQL `SUBSTRING` on a cursor hit. The store checks expiry on every request. |
| Literal search | A forward scan with bounded memory. JDBC fetches 64 KiB first and up to 256 KiB per subsequent query, checking the key and expiry on each fetch. Later slices can read ahead of a match. A missing literal may require scanning the entire result over several calls. |
| Arbitrary offset or lost cursor | Resumes at the nearest earlier byte position or scans from the start. Each request retains at most 256 positions across all results, including raw hits, page boundaries and checkpoints every 65,536 UTF-16 units. |
| JSON Pointer | Parses the UTF-8 stream directly, validates the suffix and materializes the selected value on each call. Prefer a narrow pointer or raw search for very large documents. |

Custom `ToolResultStore` implementations should override both `read` and `openStream` for efficient retrieval. The defaults load the entire value using `find`. Store immutable UTF-8 values and return an empty optional for missing or expired keys. Configure tool-call limits, connection timeouts and storage quotas at the application level. Treat retrieved content as untrusted input.

## Boundaries

- The Spring AI manager still executes tools and handles confirmation and call limits. An entirely direct batch returns its original contents to the application. Mixed batches going back to the model are budgeted.
- The processor handles a single text part per result. It leaves composite media untouched. Calls made directly to an MCP client, tools executed by a model provider and independent managers bypass the integration.
- Boot registers a specialized `ToolCallingAdvisor.Builder`. A custom builder or Tool Search takes precedence. Manual dispatch, including confirmation resumes on the application's own manager, bypasses reduction. Disabling tool advisor registration also removes both retrieval tools.
- The original tool response is already materialized in memory. Paginate at the source for very large datasets. Choose JDBC for shared access across instances unless they share a private filesystem.

## Performance measurements

[Agent cost and latency](#agent-benchmark-with-and-without-storage) · [Preview size](#choosing-a-retrieval-strategy) · [Current storage benchmarks](#preview-size-and-storage-performance) · [Earlier load tests](#concurrent-replay)

### Agent benchmark with and without storage

We ran **168 tasks** (467 model calls) through Spring AI `ChatClient.call()` with PostgreSQL 17 and four OpenAI models. The agent chose which tools to call and in what order. A tracking task asked for an eight-character code from a delivery manifest. The receipt task required using that code with a second business tool. The target row was between 50% and 62.5% of the way through each synthetic manifest. The four sizes averaged 506, 23,330, 330,628 and 1,059,273 serialized bytes.

- **Off** disables the advisor and sends the full result.
- **512-token preview** uses the previous defaults, with a 4,096-token threshold and 2,048-token pages.
- **Compact** keeps the threshold and sets `preview-tokens=128` and `page-tokens=256`. We skipped Compact for the small manifest because it stays inline.

The current defaults combine a 128-token preview with 2,048-token pages. The [scripted comparison](#choosing-a-retrieval-strategy) isolates the effect of preview size.

Each row covers 12 attempts, including incorrect answers. For each scenario, we used three different manifests and repeated the same three tasks across modes and models. Exact means the agent used the required business tools and returned only the expected code. Tokens and costs include **every model turn**, repeated history, tool definitions and generated output. Time covers the entire client call, including network and tool execution. Prices project the measured mean cost to 1,000 tasks with an equal mix of the four models. The change is relative to Off.

| Task · rows | Store | Exact | Turns | Tokens | Mean s | Median s | USD / 1,000 | Δ cost |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| Tracking · 6 | Off | 12/12 | 2.0 | 429 | 2.33 | 2.18 | 1.44 | — |
| Tracking · 6 | 512-token preview | 12/12 | 2.0 | 989 | 3.62 | 3.05 | 3.00 | +107.6% |
| Tracking · 300 | Off | 12/12 | 2.0 | 8,058 | 2.30 | 2.24 | 28.13 | — |
| Tracking · 300 | 512-token preview | 12/12 | 3.0 | 3,387 | 4.29 | 4.13 | 13.69 | -51.3% |
| Tracking · 300 | Compact | 12/12 | 3.0 | 1,735 | 4.52 | 4.22 | 5.80 | -79.4% |
| Receipt · 300 | Off | 12/12 | 3.0 | 16,058 | 3.41 | 3.19 | 29.75 | — |
| Receipt · 300 | 512-token preview | 12/12 | 4.0 | 5,793 | 9.39 | 6.57 | 14.90 | -49.9% |
| Receipt · 300 | Compact | 12/12 | 4.0 | 2,497 | 5.78 | 6.11 | 8.10 | -72.8% |
| Tracking · 4,260 | Off | 11/12 | 1.9 | 101,510 | 3.65 | 3.07 | 361.19 | — |
| Tracking · 4,260 | 512-token preview | 12/12 | 3.0 | 2,943 | 4.57 | 4.47 | 8.75 | -97.58% |
| Tracking · 4,260 | Compact | 12/12 | 3.0 | 1,734 | 4.49 | 4.79 | 5.81 | -98.39% |
| Tracking · 13,650 | Off | 12/12 | 2.0 | 354,085 | 5.03 | 4.83 | 2,456.19 | — |
| Tracking · 13,650 | 512-token preview | 12/12 | 3.0 | 2,811 | 4.98 | 5.14 | 8.59 | -99.65% |
| Tracking · 13,650 | Compact | 12/12 | 3.0 | 1,737 | 4.23 | 4.50 | 5.79 | -99.76% |

**When to enable storage.** On six rows, the retrieval tool definitions added 560 input tokens across two calls even though the result stayed inline. If results are always small, disable storage with `spring.ai.tool-result-store.enabled=false`. For a 300-row tracking lookup, Compact cut cost by 79% but added a model turn and took 4.52 s instead of 2.30 s. Across the 96 tasks that stored a manifest, the agent used `grep_tool_result` 52 times and `read_tool_result` 44 times. All 96 returned the exact code.

**At about 1 MiB**, Compact reduced total tokens by 99.51% and estimated cost by 99.76%. Sending the full manifest triggered long-context pricing and an average of 353,944 cache-write tokens per task. Compact was faster in 8 of 12 pairs. Mean time fell from 7.67 to 5.21 s for Astra but rose from 2.62 to 5.52 s for Sol. These tasks required one short lookup. Summarizing a whole document may require many pages.

<details>
<summary>Per-model results and timing variation</summary>

Values are means over three runs. SD is the sample standard deviation. A single slow API call can substantially affect a three-run mean. For example, one Terra call took 37.51 s. That receipt task took 43.06 s, which raised the four-model mean with the 512-token preview to 9.39 s (median 6.57 s).

Sol answered once without calling the manifest tool, reporting that it was unavailable. The table includes that attempt. On the 11 matched 4,260-row cases where all modes succeeded, mean cost per 1,000 tasks was USD 393.98 with Off, USD 8.61 with the 512-token preview and USD 5.96 with Compact. The corresponding mean times were 3.85, 4.59 and 4.33 s.

| Model | Task · rows | Store | Exact | Tokens | Seconds, mean ± SD | USD / 1,000 |
| --- | --- | --- | ---: | ---: | ---: | ---: |
| Luna | Tracking · 6 | Off | 3/3 | 429 | 1.48 ± 0.24 | 0.052 |
| Luna | Tracking · 6 | 512-token preview | 3/3 | 989 | 1.36 ± 0.08 | 0.108 |
| Luna | Tracking · 300 | Off | 3/3 | 8,058 | 2.05 ± 1.26 | 1.014 |
| Luna | Tracking · 300 | 512-token preview | 3/3 | 2,354 | 2.12 ± 0.20 | 0.265 |
| Luna | Tracking · 300 | Compact | 3/3 | 1,640 | 2.24 ± 0.05 | 0.192 |
| Luna | Receipt · 300 | Off | 3/3 | 16,058 | 2.30 ± 0.34 | 1.111 |
| Luna | Receipt · 300 | 512-token preview | 3/3 | 3,440 | 2.88 ± 0.24 | 0.410 |
| Luna | Receipt · 300 | Compact | 3/3 | 2,385 | 2.84 ± 0.15 | 0.279 |
| Luna | Tracking · 4,260 | Off | 3/3 | 110,717 | 5.88 ± 2.90 | 13.845 |
| Luna | Tracking · 4,260 | 512-token preview | 3/3 | 2,349 | 2.45 ± 0.34 | 0.263 |
| Luna | Tracking · 4,260 | Compact | 3/3 | 1,642 | 2.28 ± 0.25 | 0.193 |
| Luna | Tracking · 13,650 | Off | 3/3 | 354,105 | 5.19 ± 0.74 | 88.531 |
| Luna | Tracking · 13,650 | 512-token preview | 3/3 | 2,369 | 2.27 ± 0.11 | 0.266 |
| Luna | Tracking · 13,650 | Compact | 3/3 | 1,654 | 2.22 ± 0.15 | 0.195 |
| Terra | Tracking · 6 | Off | 3/3 | 429 | 2.59 ± 0.77 | 0.521 |
| Terra | Tracking · 6 | 512-token preview | 3/3 | 989 | 4.26 ± 1.00 | 1.081 |
| Terra | Tracking · 300 | Off | 3/3 | 8,058 | 2.25 ± 0.21 | 10.136 |
| Terra | Tracking · 300 | 512-token preview | 3/3 | 2,942 | 5.33 ± 2.01 | 3.459 |
| Terra | Tracking · 300 | Compact | 3/3 | 1,648 | 3.88 ± 0.44 | 1.940 |
| Terra | Receipt · 300 | Off | 3/3 | 16,058 | 3.27 ± 0.37 | 10.719 |
| Terra | Receipt · 300 | 512-token preview | 3/3 | 5,797 | 19.98 ± 20.01 | 4.986 |
| Terra | Receipt · 300 | Compact | 3/3 | 2,370 | 6.53 ± 0.68 | 2.758 |
| Terra | Tracking · 4,260 | Off | 3/3 | 110,717 | 2.52 ± 0.22 | 138.453 |
| Terra | Tracking · 4,260 | 512-token preview | 3/3 | 2,943 | 4.99 ± 1.55 | 3.453 |
| Terra | Tracking · 4,260 | Compact | 3/3 | 1,639 | 4.49 ± 0.68 | 1.916 |
| Terra | Tracking · 13,650 | Off | 3/3 | 354,078 | 4.64 ± 0.47 | 885.112 |
| Terra | Tracking · 13,650 | 512-token preview | 3/3 | 2,369 | 4.61 ± 0.48 | 2.660 |
| Terra | Tracking · 13,650 | Compact | 3/3 | 1,648 | 3.98 ± 0.22 | 1.934 |
| Sol | Tracking · 6 | Off | 3/3 | 429 | 2.20 ± 0.35 | 1.041 |
| Sol | Tracking · 6 | 512-token preview | 3/3 | 989 | 2.95 ± 0.17 | 2.161 |
| Sol | Tracking · 300 | Off | 3/3 | 8,058 | 1.90 ± 0.29 | 20.271 |
| Sol | Tracking · 300 | 512-token preview | 3/3 | 4,125 | 4.05 ± 0.13 | 10.219 |
| Sol | Tracking · 300 | Compact | 3/3 | 1,828 | 4.45 ± 0.40 | 4.235 |
| Sol | Receipt · 300 | Off | 3/3 | 16,058 | 3.13 ± 0.25 | 21.437 |
| Sol | Receipt · 300 | 512-token preview | 3/3 | 6,967 | 6.42 ± 0.11 | 10.836 |
| Sol | Receipt · 300 | Compact | 3/3 | 2,738 | 5.45 ± 0.88 | 6.255 |
| Sol | Tracking · 4,260 | Off | 2/3 | 73,888 | 1.82 ± 0.27 | 184.822 |
| Sol | Tracking · 4,260 | 512-token preview | 3/3 | 4,127 | 4.42 ± 0.13 | 10.217 |
| Sol | Tracking · 4,260 | Compact | 3/3 | 1,827 | 5.35 ± 0.89 | 4.233 |
| Sol | Tracking · 13,650 | Off | 3/3 | 354,078 | 2.62 ± 0.04 | 1,770.223 |
| Sol | Tracking · 13,650 | 512-token preview | 3/3 | 4,140 | 6.11 ± 0.77 | 10.256 |
| Sol | Tracking · 13,650 | Compact | 3/3 | 1,822 | 5.52 ± 0.61 | 4.198 |
| Astra | Tracking · 6 | Off | 3/3 | 429 | 3.06 ± 0.17 | 4.165 |
| Astra | Tracking · 6 | 512-token preview | 3/3 | 989 | 5.92 ± 4.81 | 8.645 |
| Astra | Tracking · 300 | Off | 3/3 | 8,058 | 2.99 ± 0.16 | 81.085 |
| Astra | Tracking · 300 | 512-token preview | 3/3 | 4,125 | 5.64 ± 0.48 | 40.816 |
| Astra | Tracking · 300 | Compact | 3/3 | 1,823 | 7.51 ± 1.79 | 16.835 |
| Astra | Receipt · 300 | Off | 3/3 | 16,058 | 4.95 ± 0.36 | 85.749 |
| Astra | Receipt · 300 | 512-token preview | 3/3 | 6,968 | 8.27 ± 1.52 | 43.353 |
| Astra | Receipt · 300 | Compact | 3/3 | 2,497 | 8.31 ± 1.17 | 23.099 |
| Astra | Tracking · 4,260 | Off | 3/3 | 110,717 | 4.39 ± 0.33 | 1,107.621 |
| Astra | Tracking · 4,260 | 512-token preview | 3/3 | 2,352 | 6.41 ± 1.60 | 21.056 |
| Astra | Tracking · 4,260 | Compact | 3/3 | 1,827 | 5.84 ± 1.18 | 16.909 |
| Astra | Tracking · 13,650 | Off | 3/3 | 354,078 | 7.67 ± 0.26 | 7,080.892 |
| Astra | Tracking · 13,650 | 512-token preview | 3/3 | 2,364 | 6.92 ± 0.21 | 21.165 |
| Astra | Tracking · 13,650 | Compact | 3/3 | 1,825 | 5.21 ± 0.30 | 16.829 |

</details>

<details>
<summary>Token accounting, cache prices and test conditions</summary>

Mean tokens per task, rounded independently. Each row covers all turns, including requests that sent the same tool result again. Output already includes reasoning. There were no 12-hour writes.

| Task · rows | Store | Regular input | Cache read | 30 min write | Output | Of which reasoning |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| Tracking · 6 | Off | 405.7 | 0.0 | 0.0 | 23.0 | 0.0 |
| Tracking · 6 | 512-token preview | 965.7 | 0.0 | 0.0 | 23.0 | 0.0 |
| Tracking · 300 | Off | 111.0 | 0.0 | 7,922.3 | 24.3 | 0.0 |
| Tracking · 300 | 512-token preview | 1,697.7 | 0.0 | 1,616.8 | 72.2 | 0.0 |
| Tracking · 300 | Compact | 1,663.2 | 0.0 | 0.0 | 71.7 | 0.0 |
| Receipt · 300 | Off | 115.0 | 7,923.3 | 7,971.3 | 48.7 | 0.0 |
| Receipt · 300 | 512-token preview | 1,621.8 | 1,846.5 | 2,228.4 | 96.2 | 0.0 |
| Receipt · 300 | Compact | 2,399.0 | 0.0 | 0.0 | 98.2 | 0.0 |
| Tracking · 4,260 | Off | 110.8 | 0.0 | 101,377.2 | 22.0 | 0.0 |
| Tracking · 4,260 | 512-token preview | 1,948.2 | 0.0 | 924.2 | 70.3 | 0.0 |
| Tracking · 4,260 | Compact | 1,662.6 | 0.0 | 0.0 | 71.1 | 0.0 |
| Tracking · 13,650 | Off | 111.0 | 0.0 | 353,944.0 | 29.8 | 6.2 |
| Tracking · 13,650 | 512-token preview | 2,043.5 | 0.0 | 694.8 | 72.3 | 0.0 |
| Tracking · 13,650 | Compact | 1,666.4 | 0.0 | 0.0 | 70.9 | 0.0 |

On 16 December 2026, we used the [OpenAI Standard rates](https://developers.openai.com/api/docs/pricing/) below in USD per million tokens. For **each call**, we subtracted `cached_tokens` and `cache_write_tokens` from `input_tokens` to obtain ordinary input. We priced each category exactly once using the [cache usage counters](https://developers.openai.com/api/docs/guides/prompt-caching/) and the reported write lifetime. When a single call exceeded 272,000 input tokens, the input, read and write rates doubled and the output rate rose by 50% for that entire call. These are usage-based estimates excluding taxes, credits, storage and application infrastructure.

| Model | Input | Cache read | 30 min write | 12 h write | Output |
| --- | ---: | ---: | ---: | ---: | ---: |
| `gpt-6-luna` | 0.1 | 0.01 | 0.125 | 0.25 | 0.5 |
| `gpt-6.1-terra` | 1 | 0.05 | 1.25 | 2.5 | 5 |
| `gpt-6.2-sol` | 2 | 0.1 | 2.5 | 5 | 10 |
| `gpt-6.3-astra` | 8 | 0.4 | 10 | 20 | 40 |

Across all tasks the API reported 198,258 ordinary input tokens (USD 0.54362), 117,238 cache reads (USD 0.01774), 5,720,150 writes at 30 minutes (USD 34.72114) and 9,524 output tokens (USD 0.13091). The output included 75 reasoning tokens. Twelve calls crossed the long-context threshold, all with storage disabled.

The test used library revision `b191a07`, Spring AI 2.1, Java 21, two Java tools and a local adapter from the OpenAI chat client to the Responses API. The adapter set `strict=false` for function schemas. We used low reasoning effort, implicit 30-minute caching, a distinct cache key per task, `store=false`, 768 output tokens per call, at most six calls and no automatic retries. Each trial started with empty history. For 6 and 300 rows we varied the order of Off and the 512-token preview. Compact followed those runs for 300 rows. For larger inputs we rotated the three modes across repetitions. A separate local inference test shared the host for part of the campaign.

The 467 calls cost an estimated USD 35.4134. A separate Luna setup call (108 input and 14 output tokens, USD 0.0000178) was excluded after a local metrics collection error. The scripted replays and other model checks below are separate experiments.

</details>

### Choosing a retrieval strategy

If the source supports filtering by ticket, use it to avoid sending or storing the whole document. Otherwise, try a short preview and a literal query. Use `read_tool_result` with a query for a passage around the first match. Use `grep_tool_result` for several short matches.

**Preview size alone.** We replayed 80 Spring AI tasks with PostgreSQL 17 and a scripted model. Each cell averages the same ten 300-row manifests. Only the preview size changed. Pages stayed at 2,048 tokens. All 80 tasks returned the expected code.

| Retrieval tool | Task | Previous preview (512) | Current preview (128) | Change |
| --- | --- | ---: | ---: | ---: |
| Grep | Tracking | 2,787 | 2,072 | −25.65% |
| Grep | Receipt | 4,050 | 2,980 | −26.42% |
| Read at first match | Tracking | 4,586 | 3,875 | −15.52% |
| Read at first match | Receipt | 7,649 | 6,581 | −13.96% |

Both scripted comparisons estimate cumulative input tokens with CL100K_BASE on the compact JSON containing the actual `messages` and `tools` sent to a local test endpoint. Provider chat formatting, generated output, inference time and cache discounts are excluded.

<details>
<summary>Page size and filtering at the source</summary>

This separate control used 180 scripted tasks. Each cell averages ten successful tasks.

| Strategy | Tracking, 6 rows | Tracking, 300 rows | Receipt, 300 rows |
| --- | ---: | ---: | ---: |
| Full result, store disabled | 603 | 8,623 | 17,126 |
| 512-token preview, grep snippet | 1,285 | 2,787 | 4,049 |
| Current defaults, grep snippet | 1,285 | 2,073 | 2,976 |
| 512-token preview, read at first match | — | 4,589 | 7,652 |
| Same with `page-tokens=256` | — | 2,976 | 4,427 |
| Same with both smaller limits | — | 2,260 | 3,357 |
| Filter by ticket in the source tool, store disabled | 474 | 475 | 822 |

In this scripted test, the two retrieval schemas added about 341 tokens per call even when the small result passed through unchanged. For the larger exports, the tracking code fit in the grep snippet. Smaller pages also helped when reading directly at a match. If an answer needs a longer passage, reducing either limit can add model calls. The last row changes the source tool's API and requires server-side filtering.

</details>

<details>
<summary>Tool selection on two smaller models</summary>

We repeated the 6-row and both 300-row tasks three times per mode (Off and the 512-token preview). On AI Horde, `koboldcpp/gemma-4-E4B-it` reached a final answer in 8 of 18 attempts. Four answers were exact and seven included the expected code. HTTP 403, 502 or 503 errors interrupted the other ten attempts. On a local CPU, `Qwen3-1.7B-Q4_K_M` completed all 18 attempts. Nine responses included the expected code and none met the exact output requirement.

Qwen3 supplied a JSON pointer for plain text in all six first searches on stored manifests. The original calls reused a cached prefix. We replayed those decisions with the same seeds and a cold prompt cache, changing the `pointer` description on both tools to “Optional JSON Pointer. Omit for text and when searching the whole result. Only use a path known to exist.” This added 26 prompt tokens. Valid first lookups went from 0/6 to 6/6. A valid lookup required the right reference and ticket, a zero starting offset and no nonempty pointer. This checks one tool choice only. The experiment ran outside the library and did not cover JSON documents.

</details>

### Preview size and storage performance

We compared the current defaults with revision `6087bf4`. For the same [2,000-line log](https://github.com/logpai/loghub/blob/master/BGL/BGL_2k.log), each scripted `ChatClient.call()` stored the result, searched for a timestamp and read the matching page. All **11,520 measured calls** returned the expected record with a single invocation of the source tool.

| Store | Clients | Calls/s before → after | p50 ms | p95 ms | Faster batches |
| --- | ---: | ---: | ---: | ---: | ---: |
| Local files | 8 | 685.7 → 905.0 | 8.32 → 5.92 | 25.16 → 17.70 | 5/6 |
| Local files | 24 | 648.0 → 793.1 | 20.01 → 13.77 | 66.79 → 60.58 | 6/6 |
| PostgreSQL | 8 | 132.5 → 111.3 | 29.92 → 29.10 | 206.67 → 241.19 | 3/6 |
| PostgreSQL | 24 | 196.5 → 189.5 | 87.40 → 79.47 | 281.66 → 354.54 | 3/6 |

Local throughput rose by 32% at 8 clients and 22% at 24. **PostgreSQL throughput fell by 16% and 4%** in this run. At 8 clients the mean search phase fell from 8.10 to 5.35 ms, while the phase before search grew from 46.40 to 62.08 ms. Of the 20 new calls over 500 ms at 8 clients, 16 spent over 500 ms before search. PostgreSQL reported WAL write waits during the slowest call.

<details>
<summary>Storage controls, allocation and search measurements</summary>

We used Java 21, four CPUs, two warmed JVMs alternating order, PostgreSQL 17.12 on the same host, ten HikariCP connections per JVM, synchronous commits and `max_wal_size=4GB`. Each table entry covers six batches of 240 calls per version after one warm-up batch. Throughput divides total calls by total batch time. Latencies are nearest-rank percentiles. The comparisons below used separate runs.

**JDBC binding.** With the new preview and scanner held constant, one JVM alternated three insert strategies on the same database. We ran 12 batches of 120 calls per strategy and concurrency, rotating all six orders twice, with `max_wal_size=8GB`. At 24 clients the original byte array binding reached 259.6 calls/s, encoding before checkout reached 255.2, and encoding before checkout with a known-length binary stream reached 291.8. The stream beat the original in 7 of 12 pairs at 24 clients and 4 of 12 at 8. These results do not establish a consistent throughput advantage.

**Storage sensitivity.** Repeating just the PostgreSQL comparison with its data directory on a temporary memory filesystem gave 308.4 → 294.4 calls/s at 8 clients and 293.2 → 332.8 at 24. The 24-client p95 fell from 150.69 to 133.32 ms. This diagnostic removes persistent storage latency and cannot predict durable database performance. Measure WAL waits, connection checkout and p95 on the deployment hardware before sizing the pool.

**First literal match.** Median elapsed time to open a 1 MiB ASCII result, find one short literal and extract up to 96 characters. Each cell covers 135 searches over three JVM runs. This excludes tokenization and model calls. Grep may continue scanning for more matches.

| Target | Local ms before → after | PostgreSQL ms before → after |
| --- | ---: | ---: |
| Near the start | 0.17 → 0.16 | 0.78 → 0.71 |
| Middle | 1.89 → 0.65 | 4.81 → 3.06 |
| Near the end | 3.61 → 1.10 | 8.52 → 5.44 |
| Absent | 3.59 → 1.15 | 8.80 → 5.15 |

A separate in-memory stress test used a 32-character query consisting of 31 repeated letters and a different last character. Searching 1 MiB of the repeated letter took 5.93 → 7.14 ms (median of six batches of 20 scans). The scanner uses Knuth-Morris-Pratt for queries longer than 32 UTF-16 units to limit this repeated-prefix cost.

**Writing 1 MiB.** Median heap allocations on the calling thread, measured with `ThreadMXBean` over 90 writes per case. The input string was already in memory. The file writer uses bounded buffers. JDBC retains one UTF-8 array and avoids an additional driver copy. Heap savings did not always translate into lower latency. On mixed text, median JDBC write time went from 10.51 to 13.06 ms. For a smaller 24 KiB ASCII write, median file time went from 0.42 to 0.46 ms.

| Input | Local KiB before → after | PostgreSQL KiB before → after |
| --- | ---: | ---: |
| ASCII | 1,028 → 36 | 2,050 → 1,026 |
| Mixed ASCII, accented letters and emoji | 2,948 → 33 | 3,970 → 2,946 |

</details>

### Concurrent replay

All **34,560 measured calls** returned the expected record with one source tool invocation per call. Each Spring AI `ChatClient.call()` stored a fresh copy of the [Loghub Blue Gene/L sample](https://github.com/logpai/loghub/blob/master/BGL/BGL_2k.log) (2,000 real log entries, 317,150 input bytes, 321,150 stored bytes). A scripted model searched for a timestamp on line 1,522 and read the matching page. The timings exclude remote inference and MCP transport.

| Store | Clients | Requests/s before → after | Change | p50 ms before → after | p95 ms before → after | p99 ms before → after |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Local files | 1 | 76.3 → 136.6 | +79% | 11.8 → 5.8 | 18.6 → 11.6 | 30.4 → 42.6 |
| PostgreSQL | 1 | 42.7 → 59.6 | +40% | 19.2 → 12.0 | 53.4 → 33.3 | 90.2 → 115.2 |
| Local files | 8 | 251.3 → 392.2 | +56% | 24.5 → 12.4 | 52.7 → 40.6 | 77.7 → 118.9 |
| PostgreSQL | 8 | 139.8 → 116.1 | -17% | 47.1 → 37.0 | 114.6 → 176.3 | 207.3 → 559.7 |
| Local files | 24 | 241.7 → 485.6 | +101% | 69.5 → 28.8 | 154.2 → 103.9 | 681.1 → 155.2 |
| PostgreSQL | 24 | 108.9 → 171.3 | +57% | 145.2 → 109.0 | 373.4 → 263.1 | 961.8 → 545.2 |

We ran three campaigns each for `e62078d` and `b191a07` (optimized). Each campaign used a fresh database and JVM, 240 warm-up calls per store and four batches of 240 calls per store and client count, alternating store order. Each before or after value covers 2,880 calls with no think time. Throughput divides calls by total batch time. Latencies cover the full client call and use nearest-rank percentiles. All batches are included.

The host had a four-CPU quota. Tests used Java 21, a 2 GiB maximum heap, the original 512-token preview and 2,048-token pages, and PostgreSQL 17.12 in a local container with ten HikariCP connections and `max_wal_size=1GB`. Some runs shared the machine with a separate remote model check. Host load, JVM warm-up and disk stalls varied. Local file writes and synchronous PostgreSQL commits have different durability costs.

### PostgreSQL under load

At 24 clients, the library reduced pool checkouts from **seven to four per call**. Each call still performs one insert and one page read. The scan now takes two slice queries instead of five. Mean cumulative time inside HikariCP’s `getConnection()` went from 94.0 to 64.7 ms per call. This includes scheduling and validation.

An earlier baseline reached 80.1 calls/s with a 3.84 s p99 at 24 clients. In the new baseline, one batch fell to 31.0 calls/s during a checkpoint whose slowest file sync took 5.04 s. At one sample the checkpointer was in `DataFileSync`, nine connections were waiting on `WALWrite` and one on `WalInitSync`. Slow writes can occupy the whole pool and delay reads. Waits on the write-ahead log (WAL) also occurred outside checkpoints.

As a sensitivity check, excluding the fourth batch from **every** run gives 152.9 → 168.9 calls/s at 24 clients. The baseline stall accounts for part of the observed gain. The mean search stage fell from 80.4 to 38.7 ms, while the subsequent read stage rose from 19.3 to 24.4 ms. Both stages include connection acquisition.

**Eight-client regression.** Throughput fell by 17% in the main replay even though median latency improved. All eight optimized calls over one second were in a single batch. Each spent more than 1.8 s before grep, with frequent WAL waits and negligible checkout delay. A separate control kept eight clients active and alternated two warmed JVMs on the same database, reversing order each round. With `max_wal_size=4GB` and no checkpoint during the ten pairs of 240-call batches, throughput went from 148.9 to 210.2 calls/s. The optimized version was faster in nine pairs but p99 increased from 133.3 to 212.2 ms. The throughput gain depends on workload and storage conditions.

**JDBC control.** A separate client ran the four transactions with precomputed payload and offset, skipping tokenization, scanning and Spring AI. With 4,320 measured calls per case it reached 264.0 calls/s at 8 clients and 357.6 at 24. Raising `max_wal_size` to 4 GB gave 333.9 at 24. These separate runs show that PostgreSQL can serve 24 clients here. They cannot isolate framework overhead or establish an optimal WAL size.

**Pool and compression.** Each row represents one short run of 2,400 measured calls with 24 clients, the optimized library and `max_wal_size=4GB`. Checkout time is the average across calls, adding up the four checkouts in each call.

| Connections | PostgreSQL storage | Mean bytes per value | Calls/s | Checkout ms | p95 call ms |
| ---: | --- | ---: | ---: | ---: | ---: |
| 4 | EXTERNAL | 321,150 | 152.4 | 116.18 | 302.4 |
| 10 | EXTERNAL | 321,150 | 216.2 | 51.59 | 189.1 |
| 24 | EXTERNAL | 321,150 | 220.3 | 0.08 | 174.5 |
| 10 | EXTENDED, LZ4 | 95,748 | 247.0 | 43.19 | 170.1 |
| 10 | EXTENDED, PGLZ | 85,159 | 135.2 | 75.31 | 391.1 |

Increasing the pool from 10 to 24 eliminated most checkout delay with little change in throughput. Compression saved space on these repetitive logs but can add decompression work to range reads. Test your own payloads before changing the [storage policy](#postgresql-with-jdbc).

The starter leaves pool sizing and PostgreSQL settings to the deployment. Measure checkout time alongside [PostgreSQL wait events, WAL and checkpoint statistics](https://www.postgresql.org/docs/17/monitoring-stats.html) over multiple checkpoint cycles with representative data, storage and network latency. All tests kept `fsync`, `synchronous_commit` and `full_page_writes` enabled.

### Local reads

For a 2,490,397-byte multilingual JSON file with 32,768 orders, a late scalar JSON Pointer took **7.76 → 3.51 ms**. A distant raw read took **7.07 → 5.93 ms** on a fresh reader. After a previous seek to the last order, jumps within the last quarter took **5.94 → 0.54 ms**, fetching a median of **2,269,106 → 24,576 bytes**. These are medians of 21 reads after 10 warm-ups, with 256-token pages. Response hashes matched across versions. JSON selection still processes the full document.

### Remote model and MCP

We tested Spring AI 2.1.0 with `koboldcpp/gemma-4-E4B-it` via AI Horde and a local MCP server over standard I/O. Only synthetic data went to the public model. The prompt specified the tool sequence. The model had to locate the second match and return a random eight-character receipt hidden from both the preview and the search snippets.

The optimized PostgreSQL run delivered **1,004 estimated tokens** across the preview (490), grep (79) and read (435), compared with **10,560** for the original result using CL100K_BASE. That is **90.5% less tool text** at the final turn. The test capped each result at 512 tokens. This comparison excludes prompts, tool schemas, repeated history and provider billing.

| Store and client mode | Correct receipt | Model turns per run | MCP invocations per run | Wall time before → after |
| --- | --- | ---: | ---: | ---: |
| PostgreSQL, `call()` | Yes | 4 | 1 | 81.6 s → 152.1 s |
| Local files, `stream()` | Yes | 4 | 1 | 151.8 s → 98.4 s |

An earlier local `call()` attempt stopped after grep with a provider HTTP 503. Each test allowed up to two SDK retries per model request and used a fresh receipt. Durations include public queue time. Use these individual runs to check compatibility only.

## Build and test

```sh
sh mvnw -B -ntp spring-javaformat:validate clean verify
```

The build uses scripted models, a simulated MCP client and a [real MCP client and server over standard I/O](spring-ai-autoconfigure-tool-result-store/src/test/java/io/github/mattserra06/ai/toolresult/autoconfigure/McpToolResultIntegrationTests.java). No model API key is required. H2 runs by default. To run both PostgreSQL tests, set `TOOL_RESULTS_TEST_POSTGRES_URL`, `TOOL_RESULTS_TEST_POSTGRES_USER` and `TOOL_RESULTS_TEST_POSTGRES_PASSWORD` before running `verify`. Use an isolated test database because tests create a schema and table and exercise expiry cleanup. The test user needs permission to create schemas.
