# Performance measurements

[Agent cost and latency](#agent-benchmark-with-and-without-storage) · [Preview size](#choosing-a-retrieval-strategy) · [Preview and storage](#preview-size-and-storage-performance) · [Earlier load tests](#concurrent-replay)

## PostgreSQL literal search

We replayed the [2,000-line BGL log](https://github.com/logpai/loghub/blob/master/BGL/BGL_2k.log) through a Spring AI `ChatClient`. A scripted model requested the log, searched for a timestamp on line 1,522 and read the matching page. Each call stored 321,150 bytes, produced the expected record and executed the original tool once. No inference or MCP transport was timed.

### Comparing the previous and revised implementations

The baseline was `9caf5d0`. The revision under test added database search, a streaming suffix check and batch planning. All 5,760 measured calls completed. The number of pool checkouts fell from four to three for every call. The time spent in the grep phase fell at both client counts.

| Clients | Version | Calls/s | p50 ms | p95 ms | p99 ms | Mean save ms | Mean grep ms | Mean read ms | Mean pool wait ms |
| ---: | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 8 | Previous | 284.12 | 23.96 | 48.71 | 85.50 | 17.78 | 5.91 | 3.37 | 0.01 |
| 8 | Revised | 258.14 | 25.96 | 62.94 | 107.41 | 22.77 | 3.78 | 3.48 | 0.05 |
| 24 | Previous | 245.43 | 69.36 | 183.06 | 557.77 | 49.35 | 24.49 | 15.44 | 46.51 |
| 24 | Revised | 264.59 | 72.17 | 183.41 | 246.54 | 53.51 | 15.22 | 15.76 | 43.99 |

At eight clients, slower saves outweighed the shorter grep phase. At 24 clients, p95 barely changed and p99 fell. The revised implementation won only three of six paired batches at each concurrency. These results show variability on a shared host. They do not establish a general throughput gain or a PostgreSQL client limit.

We used two Java 21 processes with four active processors each, a ten-connection HikariCP pool per process and one PostgreSQL 17.12 server. The column used `EXTERNAL`. We kept `fsync`, `synchronous_commit` and `full_page_writes` enabled and used `max_wal_size=4GB`. Each process warmed up with 240 calls at each concurrency. We then alternated process order and client count order for six rounds of 240 calls per combination. Throughput divides calls by total batch time. Percentiles use nearest ranks on complete client calls. Phase timings include the Spring AI loop. Pool waits are already included in the phases.

### Isolating the native search setting

We then ran 11,520 more calls with the same revised binaries in both JVMs, changing only `jdbc.native-search` between them. The protocol above ran for twelve measured rounds per combination with the initial process order reversed. Each row covers 2,880 successful calls. The same 4 → 3 checkout reduction held on every call.

| Clients | Native search | Calls/s | p50 ms | p95 ms | p99 ms | Mean save ms | Mean grep ms | Mean read ms | Mean pool wait ms |
| ---: | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 8 | Off | 268.40 | 22.71 | 73.62 | 138.49 | 19.48 | 5.80 | 3.38 | 0.04 |
| 8 | On | 322.20 | 20.85 | 41.23 | 95.43 | 16.55 | 3.71 | 3.42 | 0.01 |
| 24 | Off | 268.50 | 66.22 | 165.10 | 260.63 | 42.70 | 21.91 | 14.35 | 39.52 |
| 24 | On | 315.51 | 59.43 | 152.80 | 262.41 | 43.68 | 13.71 | 12.88 | 35.98 |

Enabling native search improved throughput in 9/12 pairs at eight clients and 11/12 at 24. The 24-client p99 increased 0.7%. One late ASCII lookup benefits from reducing transfers. Early hits, compressed data and multilingual payloads can behave differently. Compare the two modes on your own database and monitor save time and pool wait alongside search time. The [operating guide](postgresql.md) explains how to do this.

## Literal scanner

The Java scanner now checks the last eight UTF-16 units of longer queries before comparing a full window. We measured misses in a fresh in-memory reader. Each cell gives the median of 18 batch means from three JVMs, with 20 scans per batch and three warm-up batches per JVM. We ran the two builds in the order A, B, B, A, A, B on a shared host.

| Query and input | Previous ms | Revised ms |
| --- | ---: | ---: |
| 31 copies of `a` then `b` in 1 MiB of `a` | 8.33 | 1.55 |
| 32 copies of `a` then `b` in 1 MiB of `a` | 6.23 | 1.63 |
| `Ticket T51788` in repeated ticket rows | 1.68 | 1.16 |
| `ticket-late` in repeated ticket rows | 1.70 | 1.24 |
| `東京` in multilingual text | 2.51 | 2.30 |

A separate grep control with 20 matches of a 1,024-unit literal and a 512-token JTokkit budget reduced median calling-thread allocation from 369,520 to 291,464 bytes per operation. Median time increased from 465 to 489 µs. Scanning is only part of the cost of serializing and measuring a page.

## Deterministic manifest checks

We ran the five manifest scenarios below against the revised implementation with the default 128-token preview and 2,048-token page. A scripted Spring AI model used each of three paths for three seeds on files and PostgreSQL 17.12. The paths were storage disabled, a literal read, and a grep. The six-row manifest stayed inline in every case. The receipt task required a second business tool using the tracking code from the manifest.

All 90 calls returned the expected code. Each called the manifest tool once. The 48 stored results took one retrieval each. These checks cover the data path. They do not measure a remote model’s tool choice, token usage, cost or latency.

## Agent benchmark with and without storage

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

## Choosing a retrieval strategy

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

## Preview size and storage performance

We compared revision `9caf5d0` with revision `6087bf4`. For the same [2,000-line log](https://github.com/logpai/loghub/blob/master/BGL/BGL_2k.log), each scripted `ChatClient.call()` stored the result, searched for a timestamp and read the matching page. All **11,520 measured calls** returned the expected record with a single invocation of the source tool.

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

In this earlier revision, a separate in-memory stress test used a 32-character query consisting of 31 repeated letters and a different last character. Searching 1 MiB of the repeated letter took 5.93 → 7.14 ms (median of six batches of 20 scans). See [the follow-up scanner experiment](#literal-scanner) for the later suffix check.

**Writing 1 MiB.** Median heap allocations on the calling thread, measured with `ThreadMXBean` over 90 writes per case. The input string was already in memory. The file writer uses bounded buffers. JDBC retains one UTF-8 array and avoids an additional driver copy. Heap savings did not always translate into lower latency. On mixed text, median JDBC write time went from 10.51 to 13.06 ms. For a smaller 24 KiB ASCII write, median file time went from 0.42 to 0.46 ms.

| Input | Local KiB before → after | PostgreSQL KiB before → after |
| --- | ---: | ---: |
| ASCII | 1,028 → 36 | 2,050 → 1,026 |
| Mixed ASCII, accented letters and emoji | 2,948 → 33 | 3,970 → 2,946 |

</details>

## Concurrent replay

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

## PostgreSQL under load

This section covers the earlier `e62078d` to `b191a07` streaming comparison. See [the later native search comparison](#postgresql-literal-search) for current behavior.

At 24 clients, the library reduced pool checkouts from **seven to four per call**. Each call still performs one insert and one page read. The scanner in `b191a07` used two slice queries instead of five. Mean cumulative time inside HikariCP’s `getConnection()` went from 94.0 to 64.7 ms per call. This includes scheduling and validation.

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

Increasing the pool from 10 to 24 eliminated most checkout delay with little change in throughput. Compression saved space on these repetitive logs but can add decompression work to range reads. Test your own payloads before changing the [storage policy](../README.md#postgresql-with-jdbc).

The starter leaves pool sizing and PostgreSQL settings to the deployment. Measure checkout time alongside [PostgreSQL wait events, WAL and checkpoint statistics](https://www.postgresql.org/docs/17/monitoring-stats.html) over multiple checkpoint cycles with representative data, storage and network latency. All tests kept `fsync`, `synchronous_commit` and `full_page_writes` enabled.

## Local reads

For a 2,490,397-byte multilingual JSON file with 32,768 orders, a late scalar JSON Pointer took **7.76 → 3.51 ms**. A distant raw read took **7.07 → 5.93 ms** on a fresh reader. After a previous seek to the last order, jumps within the last quarter took **5.94 → 0.54 ms**, fetching a median of **2,269,106 → 24,576 bytes**. These are medians of 21 reads after 10 warm-ups, with 256-token pages. Response hashes matched across versions. JSON selection still processes the full document.

## Remote model and MCP

We tested Spring AI 2.1.0 with `koboldcpp/gemma-4-E4B-it` via AI Horde and a local MCP server over standard I/O. Only synthetic data went to the public model. The prompt specified the tool sequence. The model had to locate the second match and return a random eight-character receipt hidden from both the preview and the search snippets.

The optimized PostgreSQL run delivered **1,004 estimated tokens** across the preview (490), grep (79) and read (435), compared with **10,560** for the original result using CL100K_BASE. That is **90.5% less tool text** at the final turn. The test capped each result at 512 tokens. This comparison excludes prompts, tool schemas, repeated history and provider billing.

| Store and client mode | Correct receipt | Model turns per run | MCP invocations per run | Wall time before → after |
| --- | --- | ---: | ---: | ---: |
| PostgreSQL, `call()` | Yes | 4 | 1 | 81.6 s → 152.1 s |
| Local files, `stream()` | Yes | 4 | 1 | 151.8 s → 98.4 s |

An earlier local `call()` attempt stopped after grep with a provider HTTP 503. Each test allowed up to two SDK retries per model request and used a fresh receipt. Durations include public queue time. Use these individual runs to check compatibility only.
