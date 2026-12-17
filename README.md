# ![Spring AI Tool Result Store](docs/images/banner.svg)

Keep large tool results out of the model's context without losing the original text. This independent Spring Boot starter works with Spring AI's `ChatClient`, including Java tools, functions and MCP callbacks in both `call()` and `stream()`.

By default, the starter saves results over **8,192 estimated tokens** in local files or PostgreSQL. It also limits a batch to **16,384 tokens**. The model can search or read a saved result by reference without repeating the action.

[Quick start](#quick-start) · [What the model sees](#what-the-model-sees) · [Configuration](#configuration) · [Benchmarks](#benchmarks) · [Documentation](docs/README.md)

> **One tracking code, two outcomes.** On a 1 MiB manifest, compact retrieval cut estimated API cost by 99.76% and saved 0.80 s. On 300 rows, forcing storage cut cost by 79.4% but added 2.22 s. The defaults keep that smaller result inline. [See the token counts, costs and timings](#benchmarks).

## Quick start

**Java 21+ · Spring AI 2.1.0 · Spring Boot 4.2.0**

Build this independent library once from the repository root to install the snapshot in your local Maven repository.

```sh
sh mvnw clean install
```

On Windows use `.\mvnw.cmd clean install`. In a Spring AI application with a configured chat model, add **one** starter, then [register tools on your client](#use-the-existing-chatclient).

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

For production, follow the [PostgreSQL setup guide](docs/postgresql.md#set-up-the-schema) to manage the schema with Flyway or Liquibase and grant only the required privileges. Use `initialize-schema: never` when migrations own the schema. Rolling back a Spring transaction also discards results saved within it.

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

Both run inside the application. Each accepts at most 65,536 UTF-16 units of serialized arguments. The model never needs filesystem or database credentials. For clients without Boot, see [manual wiring](#manual-wiring).

## What the model sees

Suppose a delivery tool returns a 1 MiB manifest and the model needs the tracking code for one ticket. The model calls the manifest tool once. The preview shows the first and last tickets. The requested ticket, `T57983`, is in the middle, so the model searches the saved result.

![Without storage the model receives 13,650 rows. With storage it receives a preview, searches for T57983 and gets tracking code AB29D575.](docs/images/model-context.svg)

The matching excerpt already contains the answer. If the model needs more context, it can call `read_tool_result` at the match offset.

<details>
<summary>Inspect the preview, search request and matching excerpt</summary>

This example replays a benchmark manifest locally with the current defaults. The snippets shorten the preview and excerpt. The reference changes on each save.

**1. The advisor replaces the full manifest with a preview.**

```json
{
  "truncated": true,
  "estimatedTokensAtLeast": 11104,
  "countedChars": 32768,
  "ref": "a710eb8a-0d4b-4ba1-b7d3-03010f741d6b",
  "read": "read_tool_result",
  "grep": "grep_tool_result",
  "preview": "… Ticket T51000 … Ticket T64649 …"
}
```

**2. The model calls `grep_tool_result`.**

```json
{
  "ref": "a710eb8a-0d4b-4ba1-b7d3-03010f741d6b",
  "query": "Ticket T57983"
}
```

**3. The application returns the match and a position to resume the search.**

```json
{
  "matches": [
    {
      "offset": 541918,
      "content": "Ticket T57983 | tracking=AB29D575 | depot=Dublin …"
    }
  ],
  "nextOffset": 1048576
}
```

The model can answer `AB29D575` immediately. The match starts at `541918`. The separate `nextOffset` lets the model search the rest of the manifest if needed.

</details>

## Architecture

`ToolResultAdvisor` installs both retrieval tools before the Spring AI tool loop starts. The existing `ToolCallingManager` executes the tools. Its decorator passes the latest response batch to `ToolResultProcessor` before the next model call.

![ChatClient uses ToolResultAdvisor. The processor saves large results through ToolResultStore. Read and grep resolve the same scoped keys for local files and PostgreSQL.](docs/images/tool-result-architecture.svg)

A result stays inline when it fits both the individual and batch budgets. For larger batches, the processor reserves space for references before it writes anything. The original tool response still exists in application memory. A fully direct return goes straight to the caller.

[Follow a request through the classes](docs/README.md#follow-one-tool-result) · [Spring AI integration](docs/design/spring-ai-integration.md) · [PostgreSQL operations](docs/postgresql.md)

### Design choices

Some [agent harnesses](docs/design/agent-harnesses.md) give the model a file path and a shell. A Spring application may serve several tenants across multiple instances. We kept the ability to revisit the original output and gave the model two operations on one authorized result.

- **Preview and recovery.** [OpenClaw](docs/design/agent-harnesses.md#openclaw) and [OpenCode](docs/design/agent-harnesses.md#opencode) preserve the full output and show an excerpt. We keep the beginning and end when space allows. A failed save never produces a reference.
- **Two budgets.** [Hermes Agent](docs/design/agent-harnesses.md#hermes-agent) checks individual results and their combined size. We measure both in tokens, including the JSON the model will see.
- **Targeted retrieval.** [Copilot in VS Code](docs/design/agent-harnesses.md#github-copilot) makes saved JSON inspectable. [Deep Agents](docs/design/agent-harnesses.md#deep-agents) supports literal search and paged reads. We use a JSON Pointer for a known field and literal matches with text offsets for unknown locations, even in a single long line.

The trade-off is an extra model turn when the preview is insufficient. The same [scoped reference](#isolation-and-failure-handling) works with either backend. The application controls access and expiry. The model never needs a path, SQL or a shell.

## Retrieval tools

Here is a shortened response for an MCP tool that returned a large JSON document.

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
| `before`, `after` | Optional line counts for grep, each from 0 to 5. |
| `group` | Optional boolean for grep. Set to `true` to combine overlapping line excerpts. Defaults to `false`. |

### Include nearby lines

When the answer is on the line before or after a match, `grep_tool_result` can return it in the same call. For example, to find the request ID logged immediately before each failure, ask for one preceding line.

```json
{
  "ref": "ac1a9c24-24b0-4077-a617-9096db4c5f49",
  "query": "FAILED",
  "before": 1
}
```

```json
{
  "matches": [
    {"offset": 124, "content": "request=42\nFAILED payment", "contentOffset": 113}
  ]
}
```

- `before` and `after` are optional integers from 0 to 5. Set both to the same number for symmetric context, like [ripgrep](https://github.com/BurntSushi/ripgrep)'s `-C`. The search remains literal and runs inside the application or database.
- A positive count includes the matching line and up to the requested adjacent lines. For a single hit, `offset` points to the match. `contentOffset` points to the beginning of the returned text in the same selection. Use either with `read_tool_result` for a longer passage.
- The window extends at most 512 UTF-16 units on either side of the literal. Long lines and tight token budgets can shorten excerpts. Nearby matches may repeat text. Omit context when the default excerpt already contains the answer.

In [scripted tests](docs/benchmarks.md#grep-with-nearby-lines) with identical tool descriptions and short prompts, fetching one preceding line saved 60.1% of estimated task tokens compared with grep followed by a read. Adding an unnecessary line for eight matches increased usage by 11.4%.

For raw text without a line feed in the search window, grep treats an unescaped `\n` sequence as a line break to support JSON-encoded logs. This can split plain text containing a literal backslash and `n`. A string selected by JSON Pointer has already been decoded and uses actual line feeds only.

### Group nearby matches

If failures tend to occur together, add `"group": true` to a grep with `before` or `after`. For example, searching for `FAILED` with one line on each side returns both hits in one excerpt.

```json
{
  "matches": [
    {"offsets": [7, 16], "contentOffset": 0, "content": "job=42\nFAILED A\nFAILED B\nend"}
  ]
}
```

Use any entry in `offsets` to read from that match. A single hit still has `offset`. Grouping applies only to overlapping excerpts on the same page and has no effect without line context. The 512-unit limit applies to each side of each hit, so a group can be longer.

In [scripted tasks](docs/benchmarks.md#grouping-overlapping-excerpts) with short prompts, grouping saved 19.7% of estimated tokens for 20 neighboring hits with one line on either side. Five scattered hits cost 0.4% more. Leave grouping off for sparse matches.

### Pagination

**Continue a search.** Grep returns up to 20 non-overlapping matches per page, counted before grouping. With zero or omitted line counts, excerpts start at each match and span up to 96 UTF-16 units. The token budget can reduce either limit. Repeat with the same `query`, `pointer`, `group` and line counts, using the search response’s `nextOffset`, even when `matches` is empty or the next match is already visible in the context. Stop when `nextOffset` is absent.

**Continue reading.** A read page contains `offset`, `content` and an optional `nextOffset`. Keep the same pointer and omit the query once you have content. A read with a query may return only `nextOffset` if it reaches the scan limit before finding a match. Repeat the query at that offset. A final miss returns `{"error":"No match"}`. Pages can split JSON syntax.

## Configuration

All properties below are optional. The limits are estimates of **tokens in the model-visible tool text**, including JSON escaping and reference metadata. They do not include the rest of the prompt or provider-specific framing.

```yaml
spring:
  ai:
    tool-result-store:
      enabled: true
      type: auto
      max-result-tokens: 8192
      max-batch-tokens: 16384
      preview-tokens: 128
      page-tokens: 2048
      max-scan-chars: 1048576
      time-to-live: 1h
      cleanup-enabled: true
      cleanup-interval: 10m
      jdbc:
        initialize-schema: embedded
        cleanup-batch-size: 1000
        native-search: true
      # directory: /var/lib/my-app/tool-results
```

### Why these defaults?

The two offload thresholds decide **when to save**. The preview and page budgets decide **how much the model receives**. The thresholds are starting points for mixed workloads. The tests verify their behavior without establishing a universal cost optimum.

| Setting | Default |
| --- | ---: |
| `max-result-tokens` | 8,192 |
| `max-batch-tokens` | 16,384 |
| `preview-tokens` | 128 |
| `page-tokens` | 2,048 |

**One result.** A follow-up call repeats the conversation. In a [local comparison](docs/benchmarks.md#when-does-retrieval-save-tokens) with 4,096 extra prompt tokens, a single grep started saving tokens at about 5,000 result tokens. Reading a passage took about 6,700. We chose 8,192 to leave room for both paths and avoid a round trip on medium results. A short prompt and an exact search can pay off much earlier.

**One batch.** The 16,384-token budget lets two full-size results through. Three 6,000-token results total 18,000. Replacing just one with a preview of up to 128 leaves at most 12,128. This is a guardrail for parallel calls. The single-result benchmark did not optimize the batch size.

**Upgrading.** To retain the previous behavior, set both `max-result-tokens: 4096` and `max-batch-tokens: 8192`. If you configure only a smaller batch limit, Boot caps the default result limit at that value. An explicit result limit above the batch limit fails validation.

**Preview.** Most lookups need only a reference and enough context to choose the next action. In [80 scripted tasks with a 4,096-token threshold](docs/benchmarks.md#choosing-a-retrieval-strategy), reducing the preview from 512 to 128 while keeping pages at 2,048 cut estimated cumulative input by 14–26%. All 80 returned the expected code. The budget includes the reference, tool names and JSON metadata. A tight batch may leave room only for a reference and the read tool name.

**Read and grep pages.** A 2,048-token page leaves room for a passage and uses at most a quarter of the default individual ceiling. In the local replay, fetching the first 50 delivery rows required **one read at 2,048 versus seven at 256** on each of three manifests. For short lookups, try `page-tokens: 256` or use grep. Count follow-up calls before choosing a smaller page.

### Tuning and storage

- **Batch handling.** A batch contains every tool response to one assistant message. The processor reserves references for oversized results, reduces repeatable read and grep pages if needed, then selects other results for storage, largest first. An impossible batch fails before any result is saved.
- **Overrides.** If only the individual ceiling changes, the default page size shrinks to fit it and the batch ceiling grows if necessary. Explicit page and preview limits must be between 128 and the individual ceiling. The batch ceiling must accommodate one result.
- **Counting.** Spring AI's `JTokkitTokenCountEstimator` uses CL100K_BASE by default. Supply a `TokenCountEstimator` bean to match your provider. The built-in estimator counts long inputs in Unicode-safe windows of 32,768 UTF-16 units. It stops once the running count exceeds the individual limit. Custom estimators still receive the complete result. This bounds tokenizer memory and can change the estimate slightly at window boundaries. See [measurements and reproduction steps](docs/token-counting.md).
- **Search.** `max-scan-chars` bounds the work of a single search, including misses. The default allows 1,048,576 candidate start positions in UTF-16 units per literal search, including read queries. Use `nextOffset` to resume. The limit must be positive and excludes initial positioning, JSON selection, buffered lookahead and the returned page. `page-tokens` applies to both tools, including JSON escaping.
- **Opt out.** Set `enabled` to `false` to disable this auto-configuration. Use `type: file` to require local storage even with a data source.
- **Store selection.** `auto` picks JDBC when the JDBC module and a single or primary data source are present, otherwise local files. Explicit `jdbc` fails fast when the required infrastructure is missing. A custom `ToolResultStore` bean takes precedence.
- **Lifetime.** Expired results are immediately unreadable. A background task removes them after singleton initialization and then waits `cleanup-interval` between sweeps. Reads do not extend their lifetime. For replicas sharing a store, keep one sweeper active and set `cleanup-enabled: false` on the others.
- **JDBC.** Each cleanup statement deletes up to `cleanup-batch-size` expired rows. Set `native-search: false` to always scan streams. See [PostgreSQL configuration](docs/postgresql.md#search-a-stored-result) for eligibility and trade-offs.

## Isolation and failure handling

Each request gets a fresh access scope by default, including all model iterations in that request. A later request cannot read the reference just because it has the UUID. To share results across turns, supply a `ToolResultScopeResolver` bean deriving a stable scope from the authenticated user, tenant and an authorized conversation. The example assumes that the server populated the advisor context after checking access.

```java
@Bean
ToolResultScopeResolver toolResultScopeResolver() {
    return request -> (String) request.context().get("authorizedToolResultScope");
}
```

Supply the authorized scope through advisor parameters. Spring AI can forward `toolContext` to MCP servers, so keep authorization details out of it.

```java
client.prompt()
    .user(question)
    .tools(orderTools)
    .advisors(a -> a.param("authorizedToolResultScope", serverVerifiedScope))
    .call()
    .content();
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
| Literal search | Eligible raw searches use one bounded PostgreSQL query. Otherwise the scanner reads forward with bounded memory. JDBC fetches 64 KiB first and up to 256 KiB per subsequent query, checking the key and expiry on each fetch. Later slices can read ahead of a match. A missing literal may require scanning the entire result over several calls. |
| Arbitrary offset or lost cursor | After native search verifies ASCII, raw reads can seek directly to any valid offset. Otherwise the reader resumes at the nearest earlier byte position or scans from the start. Each request retains at most 256 positions across all results, including raw hits, page boundaries and checkpoints every 65,536 UTF-16 units. |
| JSON Pointer | The first lookup parses the UTF-8 document through the suffix. The reader remembers up to eight positions for strings, arrays and objects so it can seek back to a recent selection. Every call checks expiry and materializes the selected value. Prefer a narrow pointer for large documents. |

Custom `ToolResultStore` implementations should override both `read` and `openStream` for efficient retrieval. The defaults load the entire value using `find`. Store immutable UTF-8 values and return an empty optional for missing or expired keys. Configure tool-call limits, connection timeouts and storage quotas at the application level. Treat retrieved content as untrusted input.

## Boundaries

- The Spring AI manager still executes tools and handles confirmation and call limits. An entirely direct batch returns its original contents to the application. Mixed batches going back to the model are budgeted.
- The processor handles a single text part per result. It leaves composite media untouched. Calls made directly to an MCP client, tools executed by a model provider and independent managers bypass the integration.
- Boot registers a specialized `ToolCallingAdvisor.Builder`. A custom builder or Tool Search takes precedence. Manual dispatch, including confirmation resumes on the application's own manager, bypasses reduction. Disabling tool advisor registration also removes both retrieval tools.
- The original tool response is already materialized in memory. Paginate at the source for very large datasets. Choose JDBC for shared access across instances unless they share a private filesystem.

## Metrics

With a single or primary Micrometer `MeterRegistry`, Boot registers the following meters. The processor excludes tool names, references, scopes, queries and contents. A registry failure does not invalidate a successful save.

- `spring.ai.tool.result.duration` measures elapsed time by operation (`save`, `read` or `grep`). Retrieval timing starts after argument validation and includes page rendering.
- `spring.ai.tool.result.storage.failures` counts storage exceptions by operation (`save` or `retrieve`). Expired and unknown references are ordinary misses.
- `spring.ai.tool.result.stored.chars` records UTF-16 units per successful save.
- `spring.ai.tool.result.reduced.tokens` estimates the difference between the original text and the preview per successful replacement. With early counting it measures only the counted prefix.

Use provider usage counters for billing. These text estimates exclude later reads, extra turns, prompt caching and model-specific pricing.

## Benchmarks

### When does offloading start?

The starter counts the serialized tool text, including JSON escaping. A single result of **8,192 tokens stays inline**. At **8,193** it is saved. Results that individually fit can still trigger storage if their combined text exceeds **16,384 tokens**.

On our delivery manifests, the cutoff was around **311 rows**. All ten 300-row results stayed inline. All ten 320-row results were saved. A single line of JSON can also exceed the budget.

[Compare thresholds and token savings by prompt size](docs/benchmarks.md#when-does-retrieval-save-tokens) · [Check exact boundaries](docs/benchmarks.md#what-gets-stored)

### Tokens, cost and completion time

The remote trials predate the optional grep line counts and revised descriptions. We asked four models to find **one tracking code** in manifests of three sizes. Each stored lookup saved the manifest once and used one read or grep. Each row averages 12 attempts per configuration across Luna, Terra, Sol and Astra.

**Full** disables the starter. **Stored** uses the remote benchmark's Compact settings, with a 4,096-token threshold, 128-token previews and 256-token pages. **The 300-row savings require a lower threshold than today's default.** The larger manifests exceed both thresholds. The remote trials did not test the current 2,048-token pages with a 128-token preview.

![Compact retrieval compared with full results. At 300 rows, tokens fell 78.5%, cost fell 79.4% and time rose 2.22 seconds. At 13,650 rows, tokens fell 99.51%, cost fell 99.76% and time fell 0.80 seconds.](docs/images/lookup-metrics.svg)

#### Total tokens per task

The totals include all model calls, tool definitions, repeated history and generated output. For comparison, a [local check with the starter defaults](docs/benchmarks.md#how-much-tool-text-reaches-the-model) measured the tool text alone. At 320 rows, the original averaged 8,420 tokens and the preview plus one grep response averaged 171.

| Rows | Full | Stored | Saved |
| ---: | ---: | ---: | ---: |
| 300 | 8,058 | 1,735 | 78.5% |
| 4,260 | 101,510 | 1,734 | 98.3% |
| 13,650 | 354,085 | 1,737 | 99.51% |

#### Estimated API cost per 1,000 tasks in USD

| Rows | Full | Stored | Saved |
| ---: | ---: | ---: | ---: |
| 300 | 28.13 | 5.80 | 79.4% |
| 4,260 | 361.19 | 5.81 | 98.4% |
| 13,650 | 2,456.19 | 5.79 | 99.76% |

**Why is the stored cost nearly flat?** The model sees a bounded preview and one excerpt at all three sizes. The full 1 MiB manifest triggered long-context pricing. With storage, the three estimates are all about $5.80 per 1,000 lookups. Small variations in generated tokens and model-specific rates explain the [cent-level differences](docs/benchmarks.md#why-stored-lookups-cost-about-the-same). These figures exclude database and application costs.

#### Mean completion time in seconds

| Rows | Full | Stored | Change |
| ---: | ---: | ---: | ---: |
| 300 | 2.30 | 4.52 | +2.22 |
| 4,260 | 3.65 | 4.49 | +0.83 |
| 13,650 | 5.03 | 4.23 | −0.80 |

Retrieval adds a model turn. Storage was faster in **1 of 12** pairs at 300 rows, **3 of 12** at 4,260 and **8 of 12** at 13,650. Even on the largest input, Astra took 7.67 → 5.21 s while Sol took 2.62 → 5.52 s. Whole-document summaries may require many more pages.

All 36 stored lookups returned the exact code. Sol skipped the source tool once with the full 4,260-row manifest. The tables include that attempt. On the 11 successful pairs at that size, time still rose from 3.85 to 4.33 s.

### A second business tool changes the cost

The receipt task uses the same **300-row manifest** but must pass the tracking code to another tool. That step brings the stored task to four model calls, compared with three for tracking alone.

| Receipt task | Full | Stored |
| --- | ---: | ---: |
| Model calls | 3 | 4 |
| Total tokens | 16,058 | 2,497 |
| USD per 1,000 tasks | 29.75 | 8.10 |
| Mean time | 3.41 s | 5.78 s |
| Exact answers | 12/12 | 12/12 |

Storage reduced tokens by 84.4% and estimated cost by 72.8%. It added 2.37 s on average and took longer in every pair.

### Below the threshold

The six-row control measured 166–167 tool tokens. **No result was saved or retrieved.** Registering the two retrieval tools still added 560 input tokens across two calls. Mean task cost rose from $1.44 to $3.00 per 1,000 tasks and time rose from 2.33 s to 3.62 s. Increasing the threshold cannot remove tool definitions. If results are consistently small, set `spring.ai.tool-result-store.enabled=false`.

<details>
<summary>Test settings, cache pricing and current defaults</summary>

The [full benchmark](docs/benchmarks.md#agent-benchmark-with-and-without-storage) covers 168 tasks and 467 model calls with PostgreSQL 17. Each model ran three trials per scenario and setting. We used provider counts for ordinary input, cache reads and writes, and output. Estimates include long-context rates and weight all four models equally. Time covers the entire `ChatClient.call()`, including network and tool execution. Changes use unrounded means.

The six-row control used a 512-token preview budget and 2,048-token pages. The local tool text counts above are separate from the provider usage figures.

</details>

### Source filtering and model behavior

In a [scripted comparison](docs/benchmarks.md#choosing-a-retrieval-strategy) on 300 rows, filtering by ticket in the source tool used 475 estimated input tokens. Grep with a 4,096-token threshold used 2,073 and sending the full manifest used 8,623. These counts exclude model output and provider billing.

Results depend on reliable tool calling. In [separate tests with smaller models](docs/benchmarks.md#choosing-a-retrieval-strategy), Gemma returned the exact answer in 4 of 18 attempts, with 10 provider errors. A local Qwen3 model completed all 18 attempts and met the exact output requirement in none. The [MCP checks](docs/benchmarks.md#remote-model-and-mcp) used a prescribed tool sequence and included public queue time.

### Repeated lookups

When alternating between [two JSON Pointers](docs/benchmarks.md#alternating-json-pointers) in a 2.7 MB multilingual document on PostgreSQL, revisiting a field took one query instead of 12. Median latency fell from 28.35 to 0.99 ms. First visits still scanned the document. The reader retains positions and paths, checks expiry and reads the selected value again.

In [864 scripted searches](docs/benchmarks.md#dense-grep-pages), sizing dense grep pages reduced local tokenizer input by 56%. The returned pages used 0.48% fewer estimated tokens. Most of the gain came from avoiding work inside the application.

### PostgreSQL under load

Each call saved a 321,150-byte log, searched for a timestamp near the end and read the matching page. We used the default native search setting, PostgreSQL 17.12 on the same host and a pool of ten connections. Each column covers 2,880 successful calls with a scripted model. Timings exclude remote inference.

| Metric | 8 clients | 24 clients |
| --- | ---: | ---: |
| Calls/s | 322.20 | 315.51 |
| Median | 20.85 ms | 59.43 ms |
| p95 | 41.23 ms | 152.80 ms |
| p99 | 95.43 ms | 262.41 ms |

Throughput stayed close to 320 calls/s as concurrency tripled, while median latency nearly tripled. At 24 clients, calls spent an average of 35.98 ms acquiring connections. Measure pool wait and write latency on your deployment, especially with a remote database.

[Pool size at 8 to 200 clients](docs/benchmarks.md#pool-size-at-8-to-200-clients) · [Workload and search settings](docs/benchmarks.md#postgresql-literal-search) · [PostgreSQL operations](docs/postgresql.md)

## Build and test

```sh
sh mvnw -B -ntp spring-javaformat:validate clean verify
```

The build uses scripted models, a simulated MCP client and a [real MCP client and server over standard I/O](spring-ai-autoconfigure-tool-result-store/src/test/java/io/github/mattserra06/ai/toolresult/autoconfigure/McpToolResultIntegrationTests.java). No model API key is required. H2 runs by default. To run the PostgreSQL tests, set `TOOL_RESULTS_TEST_POSTGRES_URL`, `TOOL_RESULTS_TEST_POSTGRES_USER` and `TOOL_RESULTS_TEST_POSTGRES_PASSWORD` before running `verify`. Use an isolated test database because tests create a schema and table and exercise expiry cleanup. The test user needs permission to create schemas.
