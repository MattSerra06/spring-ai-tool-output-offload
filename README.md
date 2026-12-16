# Spring AI Tool Result Store

Keep large tool results out of a model's context while letting it retrieve the original data. The starter works with Spring AI's standard `ChatClient` loop, including Java tools, functions and MCP callbacks. It supports both `call()` and `stream()`.

For example, a tool returns a 30,000-token JSON document. The model receives a short preview, a reference and two retrieval tools. It can fetch the matching record without calling the original tool again. Small results pass through unchanged when the batch fits.

**Compatibility** · Java 21+ · Spring AI 2.1.0 · Spring Boot 4.2.0

[Architecture en français](docs/architecture-spring-ai-2.1.md) · [Research on agent implementations](research/agent-tool-outputs.md)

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

With a tight batch budget, a compact response may contain only `ref` and `read`. Both tools accept that reference.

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
      preview-tokens: 512
      page-tokens: 2048
      max-scan-chars: 1048576
      time-to-live: 1h
      cleanup-interval: 10m
      # directory: /var/lib/my-app/tool-results
```

- **Individual and batch limits.** A batch contains every tool response to one assistant message. The processor stores results over the individual limit first. If the batch is still too large, it reduces repeatable read and grep pages before storing other results, largest first. When only the individual ceiling is overridden, the default page and preview sizes shrink to fit it and the batch ceiling grows if necessary. Explicit page and preview limits must be between 128 and the individual ceiling. The batch ceiling must accommodate one result.
- **Counting.** Spring AI's `JTokkitTokenCountEstimator` uses CL100K_BASE by default. Supply a `TokenCountEstimator` bean to match your provider. The built-in estimator counts long inputs in Unicode-safe windows of 32,768 UTF-16 units. This bounds tokenizer memory and can change the estimate slightly at window boundaries. See [measurements and reproduction steps](docs/token-counting.md).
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

| Operation | Cost |
| --- | --- |
| First raw page, next page or match on the last raw grep page | One bounded file read or SQL `SUBSTRING` on a cursor hit. The store checks expiry on every request. |
| Literal search | A forward scan with bounded memory. JDBC fetches 64 KiB slices by key and expiry. Each slice costs a round trip. A missing literal may require scanning the entire result over several calls. |
| Arbitrary offset or lost cursor | Scans the prefix to translate UTF-16 to UTF-8. Interleaved requests can lose a cursor hint without changing the result. |
| JSON Pointer | Parses from the beginning and materializes the selected value on each call. Prefer a narrow pointer or raw search for very large documents. |

Custom `ToolResultStore` implementations should override both `read` and `openStream` for efficient retrieval. The defaults load the entire value using `find`. Store immutable UTF-8 values and return an empty optional for missing or expired keys. Configure tool-call limits, connection timeouts and storage quotas at the application level. Treat retrieved content as untrusted input.

## Boundaries

- The Spring AI manager still executes tools and handles confirmation and call limits. An entirely direct batch returns its original contents to the application. Mixed batches going back to the model are budgeted.
- The processor handles a single text part per result. It leaves composite media untouched. Calls made directly to an MCP client, tools executed by a model provider and independent managers bypass the integration.
- Boot registers a specialized `ToolCallingAdvisor.Builder`. A custom builder or Tool Search takes precedence. Manual dispatch, including confirmation resumes on the application's own manager, bypasses reduction. Disabling tool advisor registration also removes both retrieval tools.
- The original tool response is already materialized in memory. Paginate at the source for very large datasets. Choose JDBC for shared access across instances unless they share a private filesystem.

## Build and test

```sh
sh mvnw -B -ntp spring-javaformat:validate clean verify
```

The build uses scripted models, a simulated MCP client and a [real MCP client and server over standard I/O](spring-ai-autoconfigure-tool-result-store/src/test/java/io/github/mattserra06/ai/toolresult/autoconfigure/McpToolResultIntegrationTests.java). No model API key is required. H2 runs by default. To run both PostgreSQL tests, set `TOOL_RESULTS_TEST_POSTGRES_URL`, `TOOL_RESULTS_TEST_POSTGRES_USER` and `TOOL_RESULTS_TEST_POSTGRES_PASSWORD` before running `verify`. Use an isolated test database because tests create a schema and table and exercise expiry cleanup. The test user needs permission to create schemas.
