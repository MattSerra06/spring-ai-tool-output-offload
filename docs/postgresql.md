# Operating the PostgreSQL tool result store

Use the [JDBC starter](../README.md#postgresql-with-jdbc) and the PostgreSQL driver with a single or primary Spring `DataSource`. Set `type: jdbc` to fail startup if the starter cannot select a data source.

## Set up the schema

For production, run migrations as the table owner. Set the `search_path` for the application and migration roles to the same trusted schema. The bundled SQL uses unqualified names.

1. Apply [schema.sql](../spring-ai-tool-result-store-jdbc/src/main/resources/io/github/mattserra06/ai/toolresult/jdbc/schema.sql) to create the table, primary key and expiry index.
2. Apply [postgresql.sql](../spring-ai-tool-result-store-jdbc/src/main/resources/io/github/mattserra06/ai/toolresult/jdbc/postgresql.sql) for efficient range reads, or use the [LZ4 migration](#choose-a-storage-policy) below.
3. Give the runtime role schema access and table privileges. For a schema named `tools` and an application role named `tool_app`, use the following grants.

```sql
GRANT USAGE ON SCHEMA tools TO tool_app;
GRANT SELECT, INSERT, DELETE ON TABLE tools.ai_tool_result TO tool_app;
```

With Flyway or Liquibase managing the table, disable starter initialization on every instance.

```yaml
spring:
  ai:
    tool-result-store:
      type: jdbc
      time-to-live: 1h
      cleanup-enabled: true
      cleanup-interval: 10m
      jdbc:
        initialize-schema: never
        cleanup-batch-size: 1000
        native-search: true
```

For local development, set `initialize-schema: always` to run both bundled scripts on startup with a DDL-capable role. The default `embedded` skips PostgreSQL. With `always`, the bundled initializer restores `EXTERNAL` if another storage policy is active. It skips the alteration when the column already uses `EXTERNAL`.

## Search a stored result

Both `grep_tool_result` and `read_tool_result` with a literal `query` can use one PostgreSQL statement. The statement restricts the source to the scoped key and a live expiry. It searches `bytea` in 16 KiB steps, overlapping by the query length minus one so that matches crossing a boundary are visible. It returns offsets and bounded excerpts. When grep requests nearby lines, the same statement returns up to 512 extra bytes on each side of the literal. Java selects the requested lines. There is no separate query per hit. Custom stores that only implement `search` use streaming for these requests. The application still measures the serialized page and decides where to resume. This is a linear search within one result. No text index, extension or schema change is required.

The optimization requires all of the following.

- The request saved the immutable result and still knows its UTF-16 length. Only the application supplies this hint.
- The UTF-8 byte length matches the UTF-16 length, so every position in the stored text maps to exactly one byte. PostgreSQL also checks the stored size to skip compressed values.
- The full result exceeds 65,536 UTF-16 units. Even a short suffix qualifies because locating it in a stream can require scanning the entire prefix. The query contains at most 32 UTF-16 units. The scan budget is at most 4,194,304 candidate starts, with at most 20 hits and 65,536 units per excerpt.
- The lookup addresses raw text. JSON Pointer selections have independent offsets.

On save, the reader checks the first 1,024 UTF-16 units for non-ASCII characters. If it finds one, it skips the length hint and goes straight to streaming on subsequent searches. An ASCII prefix alone cannot establish that the whole value is ASCII. PostgreSQL still verifies the byte length before using byte offsets. See [pool checkouts for multilingual results](benchmarks.md#multilingual-results).

For other cases the reader scans a stream and checks expiry when it fetches each slice. When a database check rules out a result, the fallback can cost an extra round trip. A failed SQL operation produces a storage error. Set `spring.ai.tool-result-store.jdbc.native-search=false` to use streaming consistently, for example when most data is compressed or multilingual. Compare [the same workload with each setting](benchmarks.md#isolating-the-native-search-setting).

### Follow-up reads and concurrency

A completed native search, including one with no matches, confirms the whole immutable result is ASCII. The same reader can then use `offset` or `contentOffset` directly in a single `SUBSTRING`. With the default 2,048-token page, it requests at most 8,194 bytes instead of the general UTF-8 range of 24,580 bytes. These are request bounds. Actual transfer depends on the remaining bytes and the driver.

The primary key locates one result. A text index across rows would add work to every insert without helping locate a byte range in that row. The expiry index supports the ordered cleanup query. Check both plans with `EXPLAIN (ANALYZE, BUFFERS)` on representative data. PostgreSQL may prefer a sequential scan on small tables.

Standalone reads use the normal `JdbcTemplate` connection lifecycle. Inside a Spring transaction, the store keeps the caller's transaction and uses savepoints for statement errors. Reads do not request row locks. Schema changes can still block reads, and concurrent deletes may wait on each other. See the [concurrent retrieval measurements](benchmarks.md#concurrent-context-search-and-read).

## Choose a storage policy

Keep **`EXTERNAL`** for frequent paging, late matches or long scans. PostgreSQL can fetch a range from an uncompressed out-of-line `bytea` value. A compressed value can require repeated decompression from the beginning for successive `SUBSTRING` calls.

Try **LZ4** for compressible results that are written often and read sparingly. On PostgreSQL 14+ built with LZ4 support, apply this migration as the owner.

```sql
ALTER TABLE ai_tool_result
    ALTER COLUMN content SET STORAGE EXTENDED,
    ALTER COLUMN content SET COMPRESSION lz4;
```

To restore the bundled policy, apply the following migration.

```sql
ALTER TABLE ai_tool_result ALTER COLUMN content SET STORAGE EXTERNAL;
```

Schedule either change for a time when PostgreSQL can take an exclusive table lock. Existing rows keep their format until they expire. Compression can reduce disk use and write-ahead log (WAL) volume. The application still encodes the full result as UTF-8 and sends the same bytes over JDBC.

### Measurements on PostgreSQL 17.12

| Payload | Storage | Disk bytes per row | Late page | Full scan |
| --- | --- | ---: | ---: | ---: |
| 321,150 bytes | EXTERNAL | 336,128 | 11.5 µs | 0.097 ms |
| 321,150 bytes | LZ4 | 101,888 | 74.8 µs | 0.154 ms |
| 2,569,200 bytes | EXTERNAL | 2,676,736 | 10.5 µs | 0.947 ms |
| 2,569,200 bytes | LZ4 | 802,816 | 578.3 µs | 4.358 ms |

We serialized the [Loghub BGL sample](https://github.com/logpai/loghub/blob/master/BGL/BGL_2k.log) as a JSON string and concatenated eight copies for the larger input. We divided `pg_total_relation_size`, including indexes and TOAST, by 32 rows for the smaller input and 8 for the larger one. A separate 321,148-byte random base64 sample used 336,128 bytes per row with either policy.

One PL/pgSQL session read warm data in 24,580-byte pages at byte offsets 228,286 and 2,476,336. Full scans fetched 64 KiB then 256 KiB per slice. Values are medians of six batch averages after warm-up, rotating EXTERNAL, LZ4 and PGLZ through all six orders. These server timings on a shared host exclude commits, network and JVM work.

### Large values and compression

We also tested 1, 5, 10 and 50 MiB payloads on PostgreSQL 17.12. For a 50 MiB synthetic JSON Lines payload with changing IDs, the table below shows medians across three fresh single-result schemas per policy. The 24,580-byte range started 92,864 bytes before the end. Seven warm range reads per schema used `EXPLAIN (ANALYZE, BUFFERS)`. Relation size includes indexes and TOAST. WAL measures the insert transaction using the cluster-wide insertion position.

| Storage | Relation bytes | Insert WAL bytes | Shared buffer hits per late read |
| --- | ---: | ---: | ---: |
| `EXTERNAL` | 54,476,800 | 56,115,208 | 8 |
| Whole-value LZ4 | 7,110,656 | 7,246,336 | 861 |
| Experimental 256 KiB LZ4 fragments | 7,225,344 | 7,315,552 | 12 |

On 50 MiB of base64 from seeded random bytes, both whole-value policies used 54,476,800 relation bytes and eight buffer hits. The fragmented prototype used 54,853,632 bytes and eleven hits. Buffer hits count accesses, including repeat visits. These isolated tests disabled autovacuum and kept durability enabled. They do not predict steady-state storage under concurrent expiry.

The prototype used a separate table and a join. Native search would also need to handle literals that span fragments. The starter retains its single-row schema. Prefer `EXTERNAL` for frequent late reads. Measure both payload compressibility and lookup frequency before choosing LZ4.

## Manage expiry and cleanup

The settings above show the default retention and cleanup limits. Each read binds the application clock after acquiring its connection. A result that expires in the pool queue is already inaccessible, even before cleanup deletes the row. Keep application clocks synchronized. Rolling back a Spring transaction also discards results saved within it.

By default each instance starts a sweep after initialization and waits `cleanup-interval` after each sweep finishes. A sweep fixes the expiry cutoff at its start and deletes the oldest expired rows first. It stops when a batch deletes fewer rows than `cleanup-batch-size`.

For a shared store, run one sweeper and set `spring.ai.tool-result-store.cleanup-enabled=false` on the other instances. This skips both startup and periodic cleanup. Arrange failover for the sweeper or schedule `ToolResultStore.deleteExpired()` externally. Expiry checks remain active on every instance. Keep cleanup enabled for independent local stores.

Each batch commits separately unless the caller already has a transaction on the same data source. Concurrent sweeps can wait on row locks. Reduce the batch size to shorten transactions and monitor dead tuples and autovacuum as expired rows accumulate.

If a JDBC stream reader is interrupted, it throws `InterruptedIOException` before fetching its next slice. File cleanup checks interruption between entries. An interrupt does not cancel a SQL statement already in progress. Configure JDBC and pool timeouts in the application.

## Validate capacity before deployment

Compare [pool sizes under load](benchmarks.md#pool-size-at-8-to-200-clients). Run the [storage workload](benchmarks.md#postgresql-literal-search) with your expected result sizes, request rate and retention period. Include the network hop between the application and PostgreSQL. Test early, late and missing matches on representative text.

Estimate live rows by multiplying saved results per second by retention in seconds. Measure disk use per row with indexes and TOAST included. Allow extra space for delayed cleanup, dead tuples and WAL. Check pool wait, p95 and p99 latency across several checkpoints and cleanup cycles before choosing a storage policy.

## Diagnose slow requests

Compare HikariCP acquisition time and pending requests with SQL and commit latency. When the pool fills, sample `pg_stat_activity` wait events. `WALWrite` and `WALSync` can explain why writes hold connections while reads queue. Compare changes in `pg_stat_wal`, `pg_stat_io` and `pg_stat_checkpointer` on [PostgreSQL 17](https://www.postgresql.org/docs/17/monitoring-stats.html) over several checkpoint cycles.

Test one change at a time with representative payloads, network latency and concurrency. Keep durability settings fixed and compare throughput, p99 latency and disk growth. Increasing the pool can reduce checkout time with little change in throughput.
