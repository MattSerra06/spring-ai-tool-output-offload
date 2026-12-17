# Spring AI Tool Result Store

Keep large tool results out of the model’s context. This Spring AI starter saves the original text in local files or PostgreSQL. The model gets a short preview and a reference it can search or read without repeating the action.

[Quick start](#quick-start) · [Architecture](#architecture) · [Design choices](#design-choices) · [Configuration](#configuration) · [Benchmarks](docs/benchmarks.md) · [Code guide](docs/README.md)

## Tokens, cost and completion time

**The six-row result stayed inline.** Enabling the starter still added two tool definitions to each model call. On the three mid-sized tasks, storage lowered the API bill but added a model call. Only the 1 MiB lookup was both cheaper and faster on average.

The starter decides by **estimated tokens**. A result stays inline up to 4,096 tokens if the batch also fits within 8,192. [Why these defaults?](#why-these-defaults)

We compared the same tasks with the starter enabled and disabled on Luna, Terra, Sol and Astra. Each row shows the change relative to sending the full result with the starter disabled. We averaged 12 attempts per configuration. **Positive time means slower.**

| Rows | Tokens | Cost | Time (s) |
| ---: | ---: | ---: | ---: |
| 6 | +130.6% | +107.6% | +1.29 |
| 300 | −78.5% | −79.4% | +2.22 |
| 300¹ | −84.4% | −72.8% | +2.37 |
| 4,260 | −98.3% | −98.4% | +0.83 |
| 13,650 | −99.51% | −99.76% | −0.80 |

The agent looked up a tracking code. The task marked ¹ also required a signed receipt from another tool. The four larger comparisons use **Compact** (128-token previews, 256-token pages). The six-row test never needed a preview. The starter defaults to 128-token previews and 2,048-token pages.

- **6 rows · 506 bytes.** No save, read or grep. The two tool definitions added 560 input tokens across two model calls. Mean time rose from 2.33 to 3.62 s and estimated cost more than doubled. This timing includes remote inference and network variability.
- **300 rows · 23 KB.** The manifest exceeded the individual limit and was saved once. Tracking took 2.30 → 4.52 s and was faster in only 1 of 12 pairs. The receipt took 3.41 → 5.78 s and was slower in all 12.
- **4,260 rows · 331 KB.** Mean time rose from 3.65 to 4.49 s. Compact returned 12/12 exact answers. The full result scored 11/12 because Sol skipped the source tool once. Excluding that pair, time still rose from 3.85 to 4.33 s.
- **13,650 rows · 1 MiB.** Total tokens fell from 354,085 to 1,737 and estimated cost from $2.4562 to $0.0058 per task. The full result triggered long-context pricing. Mean time fell from 5.03 to 4.23 s across models. Compact was [faster in 8 of 12 pairs](docs/benchmarks.md#how-often-was-storage-faster). Astra took 7.67 → 5.21 s while Sol took 2.62 → 5.52 s.

**When to use it.** Filter at the source when the tool supports it. For consistently small results, disable the starter with `spring.ai.tool-result-store.enabled=false`. Storage is useful when the tool must return a large document and the answer fits in a short excerpt. We did not measure whole-document summaries or tasks that need many pages.

<details>
<summary>Estimated cost per 1,000 tasks and test settings</summary>

| Rows | Starter off | Starter on |
| ---: | ---: | ---: |
| 6 | $1.44 | $3.00 |
| 300 | $28.13 | $5.80 |
| 300¹ | $29.75 | $8.10 |
| 4,260 | $361.19 | $5.81 |
| 13,650 | $2,456.19 | $5.79 |

These are projected API charges per 1,000 tasks with an equal mix of the four models. The estimates include ordinary input, cache reads and writes, output and long-context pricing across every turn. They exclude application and database costs.

The [full benchmark](docs/benchmarks.md#agent-benchmark-with-and-without-storage) covers 168 tasks and 467 model calls with PostgreSQL 17. Each model ran three trials per scenario and setting. Time covers the entire `ChatClient.call()`, including the network and tool execution. Changes use unrounded means and include incorrect answers.

The 512-token preview and 2,048-token page settings were used for the six-row test and also cut cost on both 300-row tasks, by 51.3% for tracking and 49.9% for receipts. Mean times rose to 4.29 and 9.39 s. One 43.06 s receipt task raised the latter mean well above the 6.57 s median.

[All models and settings](docs/benchmarks.md#agent-benchmark-with-and-without-storage) · [90 local checks at current defaults](docs/benchmarks.md#deterministic-manifest-checks)

</details>

## What the model sees

In the 1 MiB example, the model calls the manifest tool once. The preview shows the first and last tickets. The requested ticket, `T57983`, is in the middle, so the model searches the saved result.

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

## Quick start

**Java 21+ · Spring AI 2.1.0 · Spring Boot 4.2.0**

This independent starter supports `call()` and `stream()` with Java tools, functions and MCP callbacks. Build the snapshot from this checkout once to make it available in your local Maven repository.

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

Both run inside the application. Each accepts at most 65,536 UTF-16 units of serialized arguments. Neither needs filesystem or database credentials from the model.

## Architecture

`ToolResultAdvisor` installs both retrieval tools before the Spring AI tool loop starts. The existing `ToolCallingManager` executes the tools. Its decorator passes the latest response batch to `ToolResultProcessor` before the next model call.

![ChatClient uses ToolResultAdvisor. The processor saves large results through ToolResultStore. Read and grep resolve the same scoped keys for local files and PostgreSQL.](docs/images/tool-result-architecture.svg)

A result stays inline when it fits both the individual and batch budgets. For larger batches, the processor reserves space for references before it writes anything. The original tool response still exists in application memory. A fully direct return goes straight to the caller.

[Follow a request through the classes](docs/README.md#follow-one-tool-result) · [Architecture en français](docs/architecture-spring-ai-2.1.md) · [PostgreSQL operations](docs/postgresql.md)

### Design choices

Local agents can give a model a file path and a shell. A Spring application may serve several tenants across multiple instances. We kept the ability to revisit the original output and gave the model two operations on one authorized result.

- **Preview and recovery.** [OpenClaw](research/agent-tool-outputs.md#openclaw) and [OpenCode](research/agent-tool-outputs.md#opencode) preserve the full output and show an excerpt. We keep the beginning and end when space allows. A failed save never produces a reference.
- **Two budgets.** [Hermes Agent](research/agent-tool-outputs.md#hermes-agent) checks individual results and their combined size. We measure both in tokens, including the JSON the model will see.
- **Targeted retrieval.** [Copilot in VS Code](research/agent-tool-outputs.md#github-copilot) makes saved JSON inspectable. [Deep Agents](research/agent-tool-outputs.md#six-autres-implémentations) supports literal search and paged reads. We use a JSON Pointer for a known field and literal matches with text offsets for unknown locations, even in a single long line.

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
| `max-result-tokens` | 4,096 |
| `max-batch-tokens` | 8,192 |
| `preview-tokens` | 128 |
| `page-tokens` | 2,048 |

**One result.** A 4,096-token ceiling keeps short answers available immediately and limits the space one tool can occupy. In a [local replay of the benchmark manifests](docs/benchmarks.md#offload-thresholds-and-page-size), the six-row results measured 166–167 tokens and triggered zero writes. The 300-row results measured 7,893–7,912 tokens and triggered one write each. A single long line can also exceed the ceiling.

**One batch.** The 8,192-token budget lets two full-size results through. It also catches parallel calls that would individually fit. Three 3,000-token results total 9,000. Replacing just one with a preview of up to 128 leaves at most 6,128. A batch that fits exactly stays inline if each result fits.

**Preview.** Most lookups need only a reference and enough context to choose the next action. In [80 scripted tasks](docs/benchmarks.md#choosing-a-retrieval-strategy), reducing the preview from 512 to 128 while keeping pages at 2,048 cut estimated cumulative input by 14–26%. All 80 returned the expected code. The budget includes the reference, tool names and JSON metadata. A tight batch may leave room only for a reference and the read tool name.

**Read and grep pages.** A 2,048-token page leaves room for a passage and still fits within half the individual ceiling. In the local replay, fetching the first 50 delivery rows required **one read at 2,048 versus seven at 256** on each of three manifests. For short lookups, try `page-tokens: 256` or use grep. Count follow-up calls before choosing a smaller page.

### Tuning and storage

- **Batch handling.** A batch contains every tool response to one assistant message. The processor reserves references for oversized results, reduces repeatable read and grep pages if needed, then selects other results for storage, largest first. An impossible batch fails before any result is saved.
- **Overrides.** If only the individual ceiling changes, the default page size shrinks to fit it and the batch ceiling grows if necessary. Explicit page and preview limits must be between 128 and the individual ceiling. The batch ceiling must accommodate one result.
- **Counting.** Spring AI's `JTokkitTokenCountEstimator` uses CL100K_BASE by default. Supply a `TokenCountEstimator` bean to match your provider. The built-in estimator counts long inputs in Unicode-safe windows of 32,768 UTF-16 units. It stops once the running count exceeds the individual limit. Custom estimators still receive the complete result. This bounds tokenizer memory and can change the estimate slightly at window boundaries. See [measurements and reproduction steps](docs/token-counting.md).
- **Search.** `max-scan-chars` bounds the work of a single search, including misses. The default allows 1,048,576 candidate start positions in UTF-16 units per literal search, including read queries. Use `nextOffset` to resume. The limit must be positive and excludes initial positioning, JSON selection, buffered lookahead and the returned page. `page-tokens` applies to both tools, including JSON escaping.
- **Opt out.** Set `enabled` to `false` to disable this auto-configuration. Use `type: file` to require local storage even with a data source.
- **Store selection.** `auto` picks JDBC when the JDBC module and a single or primary data source are present, otherwise local files. Explicit `jdbc` fails fast when the required infrastructure is missing. A custom `ToolResultStore` bean takes precedence.
- **Lifetime.** Expired results are immediately unreadable. A background task removes them after singleton initialization and then waits `cleanup-interval` between sweeps. Reads do not extend their lifetime.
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
| Arbitrary offset or lost cursor | Resumes at the nearest earlier byte position or scans from the start. Each request retains at most 256 positions across all results, including raw hits, page boundaries and checkpoints every 65,536 UTF-16 units. |
| JSON Pointer | Parses the UTF-8 stream directly, validates the suffix and materializes the selected value on each call. Prefer a narrow pointer or raw search for very large documents. |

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

## Performance measurements

The [agent comparison](#tokens-cost-and-completion-time) measures complete tasks with remote models. The following checks cover source filtering, tool selection and database load.

### Source filtering and model behavior

In a [scripted comparison](docs/benchmarks.md#choosing-a-retrieval-strategy) on 300 rows, filtering by ticket in the source tool used 475 estimated input tokens. Grep at current defaults used 2,073 and sending the full manifest used 8,623. These counts exclude model output and provider billing.

Results depend on reliable tool calling. In [separate tests with smaller models](docs/benchmarks.md#choosing-a-retrieval-strategy), Gemma returned the exact answer in 4 of 18 attempts, with 10 provider errors. A local Qwen3 model completed all 18 attempts and met the exact output requirement in none. The [MCP checks](docs/benchmarks.md#remote-model-and-mcp) used a prescribed tool sequence and included public queue time.

### PostgreSQL under load

Each call saved a 321,150-byte log, searched for a timestamp near the end and read the matching page. We used the default native search setting, PostgreSQL 17.12 on the same host and a pool of ten connections. Each column covers 2,880 successful calls with a scripted model. Timings exclude remote inference.

| Metric | 8 clients | 24 clients |
| --- | ---: | ---: |
| Calls/s | 322.20 | 315.51 |
| Median | 20.85 ms | 59.43 ms |
| p95 | 41.23 ms | 152.80 ms |
| p99 | 95.43 ms | 262.41 ms |

Throughput stayed close to 320 calls/s as concurrency tripled, while median latency nearly tripled. At 24 clients, calls spent an average of 35.98 ms acquiring connections. Measure pool wait and write latency on your deployment, especially with a remote database.

[Workload and search settings](docs/benchmarks.md#postgresql-literal-search) · [PostgreSQL operations](docs/postgresql.md)

## Build and test

```sh
sh mvnw -B -ntp spring-javaformat:validate clean verify
```

The build uses scripted models, a simulated MCP client and a [real MCP client and server over standard I/O](spring-ai-autoconfigure-tool-result-store/src/test/java/io/github/mattserra06/ai/toolresult/autoconfigure/McpToolResultIntegrationTests.java). No model API key is required. H2 runs by default. To run the PostgreSQL tests, set `TOOL_RESULTS_TEST_POSTGRES_URL`, `TOOL_RESULTS_TEST_POSTGRES_USER` and `TOOL_RESULTS_TEST_POSTGRES_PASSWORD` before running `verify`. Use an isolated test database because tests create a schema and table and exercise expiry cleanup. The test user needs permission to create schemas.
