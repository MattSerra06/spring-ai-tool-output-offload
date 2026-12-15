# Spring AI Tool Result Store

Keep large tool results out of a model's context while letting it retrieve the original data. The starter works with Spring AI's standard `ChatClient` loop, including Java tools, functions and MCP callbacks. It supports both `call()` and `stream()`.

For example, a tool returns a 30,000-token JSON array. The model receives a short preview, a reference and the name of a local read tool. It can fetch the matching record without calling the original tool again. Small results pass through unchanged.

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

For a database managed with Flyway or Liquibase, apply [schema.sql](spring-ai-tool-result-store-jdbc/src/main/resources/io/github/mattserra06/ai/toolresult/jdbc/schema.sql) in a migration and set `initialize-schema: never`. The default `embedded` creates the table on H2 only among the tested databases. The application needs SELECT, INSERT and DELETE on `AI_TOOL_RESULT`. Automatic initialization also needs DDL privileges and fails on SQL errors by default. JDBC writes participate in an existing Spring transaction. Rolling it back invalidates new references. Savepoints isolate ordinary SQL errors from the caller.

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

The starter adds `read_tool_result` on requests with tools. This name is reserved. The model can ask for more data without any application-side dispatch code.

## What the model sees

A shortened example of a stored result follows.

```json
{
  "truncated": true,
  "estimatedTokens": 30000,
  "ref": "ac1a9c24-24b0-4077-a617-9096db4c5f49",
  "read": "read_tool_result",
  "preview": "[{\"id\":1 … \"id\":5000}]"
}
```

The model can pass these arguments to `read_tool_result` to locate a value inside a structured MCP result.

```json
{
  "ref": "ac1a9c24-24b0-4077-a617-9096db4c5f49",
  "pointer": "/structuredContent/orders",
  "query": "FAILED"
}
```

| Argument | Meaning |
| --- | --- |
| `ref` | Required opaque UUID returned by this model interaction. |
| `pointer` | Optional JSON Pointer, such as `/0/text` for the first classic MCP text block. Selection happens before search. |
| `query` | Optional case-sensitive literal. The page starts at the first match at or after the offset. |
| `offset` | Starts at zero. Pass back the exact `nextOffset` from the last page. It counts UTF-16 units in the selected text. |

A page contains `offset`, `content` and, when there is more text, `nextOffset`. Keep the same pointer and omit the query to continue reading from a match. Pages can split JSON syntax. Use a pointer to read an individual field from a large one-line document.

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
      time-to-live: 1h
      cleanup-interval: 10m
      # directory: /var/lib/my-app/tool-results
```

- **Individual and batch limits.** A batch contains every tool response to one assistant message. The largest results are stored first. When only the individual ceiling is overridden, the default page and preview sizes shrink to fit it and the batch ceiling grows if necessary. Explicit page and preview limits must be between 128 and the individual ceiling. The batch ceiling must accommodate one result.
- **Counting.** Spring AI's `JTokkitTokenCountEstimator` uses CL100K_BASE by default. Supply a `TokenCountEstimator` bean to match your provider. A line break has no special role in the budget.
- **Store selection.** `auto` picks JDBC when the JDBC module and a single or primary data source are present, otherwise local files. Explicit `jdbc` fails fast when the required infrastructure is missing. A custom `ToolResultStore` bean takes precedence.
- **Lifetime.** Expired results are immediately unreadable. A background task removes them periodically. Reads do not extend their lifetime.

## Isolation and failure handling

Each request gets a fresh access scope by default, including all model iterations in that request. A later request cannot read the reference just because it has the UUID. To share results across turns, supply a `ToolResultScopeResolver` bean deriving a stable scope from the authenticated user, tenant and an authorized conversation. The example assumes that the server populated the advisor context after checking access.

```java
@Bean
ToolResultScopeResolver toolResultScopeResolver() {
    return request -> (String) request.context().get("authorizedToolResultScope");
}
```

Keep the store private. Contents are saved as plain UTF-8 data. Apply storage permissions, encryption and retention appropriate to your data. Spring AI observations may see original results before storage.

If a write fails, the model receives a bounded preview marked `recoverable: false`. Overly large parallel reads may receive a request to read fewer pages. If the batch cannot fit even after reduction, the processor fails explicitly. Tools may already have run, so avoid automatically retrying actions.

## Manual wiring

When building a client without Spring Boot, use the core artifact `spring-ai-tool-result-store`. This example uses a Spring AI `ChatModel model` and an application-owned directory.

```java
var store = new FileSystemToolResultStore(Path.of("private-tool-results"));
var processor = new ToolResultProcessor(store, new JTokkitTokenCountEstimator(),
        ToolResultLimits.defaults());
var advisor = ToolResultAdvisor.builder(processor).build();
ChatClient client = ChatClient.builder(model).defaultAdvisors(advisor).build();
```

Use `ToolResultAdvisor.builder(processor).toolCallingManager(manager)` to keep an existing manager. Pass the processor explicitly. The no-argument `builder()` inherited from Spring AI creates an ordinary tool advisor. Schedule `store.deleteExpired()` yourself when running outside Boot. The library's classes are in `io.github.mattserra06.ai.toolresult` and the JDBC implementation is in its `jdbc` subpackage.

## Boundaries

- The Spring AI manager still executes tools and handles confirmation and call limits. An entirely direct batch returns its original contents to the application. Mixed batches going back to the model are budgeted.
- The processor handles a single text part per result. It leaves composite media untouched. Calls made directly to an MCP client, tools executed by a model provider and independent managers bypass the integration.
- Boot registers a specialized `ToolCallingAdvisor.Builder`. A custom builder or Tool Search takes precedence. Manual dispatch, including confirmation resumes on the application's own manager, bypasses reduction. Disabling tool advisor registration also removes the reader.
- The initial result is materialized in memory. Sequential raw pages use bounded file reads or SQL substrings. Searches, JSON pointers and arbitrary offsets can reload the full text. Paginate at the source for very large datasets.

## Build and test

```sh
sh mvnw clean verify
sh mvnw spring-javaformat:apply
```

The build uses a scripted model and a simulated MCP client. No model API key is required. H2 runs by default. To run both PostgreSQL tests, set `TOOL_RESULTS_TEST_POSTGRES_URL`, `TOOL_RESULTS_TEST_POSTGRES_USER` and `TOOL_RESULTS_TEST_POSTGRES_PASSWORD` before running `verify`. Use an isolated test database because tests create a schema and table and exercise expiry cleanup. The test user needs permission to create schemas.
