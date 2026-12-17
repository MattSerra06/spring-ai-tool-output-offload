# Performance measurements

[Repeated lookups and dense grep](#repeated-lookups-and-dense-grep) · [Grep context](#grep-with-nearby-lines) · [Offload thresholds](#when-does-retrieval-save-tokens) · [Agent cost and latency](#agent-benchmark-with-and-without-storage) · [API cost breakdown](#why-stored-lookups-cost-about-the-same) · [Tool text](#how-much-tool-text-reaches-the-model) · [Preview size](#choosing-a-retrieval-strategy) · [PostgreSQL search](#postgresql-literal-search) · [Pool and compression](#postgresql-under-load)

## Repeated lookups and dense grep

These tests run locally. The first three experiments use `b2acc59` as the baseline. The [remote model trials](#agent-benchmark-with-and-without-storage) used an earlier release.

### Grouping overlapping excerpts

Use [`group`](../README.md#group-nearby-matches) when the same lines appear in several grep excerpts. It defaults to `false`. The table shows mean estimated input plus output tokens across all turns with a short prompt. The control uses the updated tool definitions with grouping off. Percentages compare grouping with the original, using unrounded means.

| Log and lines requested on each side | Original | Control | Grouped¹ | Change | Change with longer prompt |
| --- | ---: | ---: | ---: | ---: | ---: |
| Small inline result | 1,100 | 1,100 | 1,100 | 0% | 0% |
| Two neighboring hits, one line | 1,952 | 1,951 | 1,936 | −0.8% | −0.1% |
| Five scattered hits, one line | 2,188 | 2,190 | 2,197 | +0.4% | +0.1% |
| Twenty neighboring hits, one line | 5,370 | 5,368 | 4,312 | −19.7% | −4.9% |
| Twenty neighboring hits, five lines | 8,725 | 8,729 | 4,649 | −46.7% | −16.2% |

¹ The script set `group=true` only when asking for context. For scattered hits the argument adds tokens without removing duplicate text. The inline task needed no grep. Both twenty-hit cases still took four model calls, including a follow-up search. A small page budget can split overlapping groups and reduce the benefit.

We ran 1,080 scripted Spring AI tasks across nine scenarios, ten seeds, two prompt lengths, two stores (files and PostgreSQL 17) and three variants. Each mean covers 20 tasks. The other four scenarios searched for one, two, four or eight literals without line context. The longer prompt appended 4,096 copies of ` context`. All scripts fetched the log once, returned the expected ordered job codes and preserved the hit count and number of model calls.

A loopback HTTP endpoint supplied scripted replies. JTokkit counted the serialized messages and tool definitions on every request and each assistant reply, including tool arguments. The tool definitions cost 375 tokens per request in all three variants. Generated references can vary slightly in token count. We used the default 8,192-token threshold, 128-token preview and 2,048-token page. This experiment measures token estimates only. It cannot predict how often a model would choose grouping, provider charges or task latency.

### Alternating JSON Pointers

The reader now remembers up to eight scoped positions per request. With one position, each new pointer displaced the previous one. The table compares median read latency and SQL statements per read on local PostgreSQL 17.

| Access pattern | SQL statements | Median ms |
| --- | ---: | ---: |
| Repeat one string | 1 → 1 | 0.91 → 0.89 |
| Alternate two strings | 12 → 1 | 28.35 → 0.99 |
| Rotate through eight strings | 12 → 1 | 43.22 → 0.85 |
| Visit a different string each time | 12 → 12 | 20.70 → 21.18 |

The 2,736,164-byte document held 32,768 multilingual orders. Alternating between `/orders/16000/status` and `/orders/32766/status` reduced JDBC payload per repeat read from the entire document to 65,536 or 151 bytes, depending on the remaining suffix. New or evicted paths still require a full parse. The selected value is materialized on each call.

We used 256-token pages and four JVMs in baseline, candidate, candidate, baseline order. Each pattern had 16 warm-ups and 24 timed reads per JVM, giving 48 observations per variant. Shared host load affects latency. Query counts and transferred bytes provide a more stable comparison.

### Multilingual results

When a non-ASCII character occurs in the first 1,024 UTF-16 units, the reader avoids an unsuccessful [native search attempt](postgresql.md#search-a-stored-result). On a 425,995-byte multilingual result, an early match took **one pool checkout instead of two**. A miss took three instead of four. Checkout counts stayed the same for ASCII text and for text with its first non-ASCII character beyond the prefix.

We counted HikariCP checkouts on PostgreSQL 17 over 12 paired rounds of 20 searches per case and variant after three warm-ups. We measured connection acquisitions. Pool wait time was outside the scope of this test. In a separate microbenchmark, recording the length hint for a large ASCII string took 247 ns at the median, up from 17 ns. The prefix check runs once per save to a searchable store.

### Earlier experiments

The following measurements compare `7e23607` with `b2acc59`.

### JSON Pointer on PostgreSQL

When the same reader returns to the same JSON string, object or array, it can reuse the byte position recorded during the first parse. Every call reopens the store with the scoped key, checks expiry and parses the selected value. At the time of this experiment, the reader retained one position and no selected content. The [alternating lookup test](#alternating-json-pointers) covers the current eight-entry history.

| Operation | SQL calls | Payload bytes read | Median ms |
| --- | ---: | ---: | ---: |
| First lookup of a late string | 12 → 12 | 2,703,396 → 2,703,396 | 13.91 → 14.05 |
| Repeat that lookup | 12 → 1 | 2,703,396 → 149 | 12.27 → 0.56 |
| Repeat a late object lookup | 12 → 1 | 2,703,396 → 174 | 12.83 → 0.70 |
| Repeat a string lookup in the middle | 12 → 1 | 2,703,396 → 65,536 | 12.45 → 0.79 |
| Repeat grep inside a long string | 12 → 2 | 2,703,396 → 327,680 | 17.18 → 3.22 |
| Raw read near the end, fresh reader | 12 → 12 | 2,703,396 → 2,703,396 | 12.64 → 13.03 |

We used 32,768 multilingual orders, a 256-token page, JTokkit and a local PostgreSQL 17 database with `EXTERNAL` storage. Four JVMs ran in baseline, candidate, candidate, baseline order. Each row covers 30 measured calls per implementation after five warm-ups per JVM and case. Response hashes matched. Byte counts sum the binary slices returned by JDBC, excluding protocol overhead. The 149-byte result reflects the short distance to the end of this fixture. A middle lookup usually fetches at least the initial 64 KiB slice.

### Dense grep pages

JTokkit can measure a prefix of a large match list before formatting the entire page. If that prefix fits, the renderer still tries the full list. It measures the exact serialized response, including the continuation, before returning it. Page boundaries may change. Always follow `nextOffset`.

We exhausted **864 synthetic searches** with 28 ordered matches each. We varied the order of cheap and expensive excerpts, 32 seeds, zero, one or five preceding lines, and page budgets of 128, 256 and 2,048 tokens. All 24,192 hits were recovered in order per implementation.

| Metric across all searches | Baseline | Prefix sizing | Change |
| --- | ---: | ---: | ---: |
| UTF-16 units passed to the tokenizer | 79,057,741 | 34,782,466 | −56.0% |
| Pages needed | 13,624 | 12,288 | −9.81% |
| Estimated tokens in returned pages | 2,550,701 | 2,538,409 | −0.48% |

318 searches used fewer pages, 542 were unchanged and four needed one additional page. The savings came from the smaller budgets. All three totals stayed unchanged at 2,048 in this fixture. A separate dense log with five lines on both sides at 2,048 reduced tokenizer input from 184,317 to 139,956 units. Highly repetitive text at the same budget increased it from 47,552 to 56,757 because a fitting prefix triggered another measurement of the full list. Tokenizer work includes discarded candidates. Only the returned pages reach the model. These tests exclude history, tool definitions and model output.

### Repeated action results

The built-in estimator can reuse the previous action's complete count or its measured prefix within one batch. Each result still counts toward the batch budget. Saved results get separate keys and a preview when space permits. With four results of about 1,005,000 characters each per batch, we measured the processor with a counting store that discarded the writes.

| Payloads | Median thread CPU per batch | Median allocated KiB |
| --- | ---: | ---: |
| Identical | 2.51 → 1.11 ms | 1,747 → 653 |
| Same measured prefix, different tails | 2.45 → 1.02 ms | 1,737 → 642 |
| Different first character | 2.42 → 2.40 ms | 1,748 → 1,749 |

Each side pools 110 batches after 24 warm-up batches per JVM. Every batch made four saves. The optimization reduces local work and leaves the model's token budget unchanged. Custom estimators still see each input separately.

## Grep with nearby lines

Use `before` or `after` when the answer lies close to a known literal. A single grep can replace a search followed by one or more reads. Omit both options when the answer fits within the default excerpt, which starts at the match and spans up to 96 UTF-16 units. For a long passage, read from the match directly.

### Estimated tokens per task

Before adding grouping, we ran **720 local scripted tasks** with Spring AI, ten synthetic logs per case, two prompt lengths and both file storage and PostgreSQL 17. Each cell averages 20 runs with a short prompt. All runs returned the expected codes and called the source tool once.

| Evidence needed | Original | Same strategy¹ | With context² |
| --- | ---: | ---: | ---: |
| Small inline result | 1,155 | 1,101 | 1,101 |
| One code at the match | 1,894 | 1,814 | 1,815 |
| One line after the match | 3,793 | 3,712 | 1,836 |
| One line before the match | 4,712 | 4,600 | 1,836 |
| One line before each of three matches | 8,980 | 8,877 | 1,948 |
| Eight codes on matching lines | 2,189 | 2,110 | 2,350 |

¹ The original uses the tool definitions at `dbfbe5b`. The middle column repeats the original tool calls with the new definitions. The full set of schemas in this fixture dropped from 402 to 375 estimated tokens per request. This accounts for the savings on small inline results.

² The final column uses the new definitions and requests one adjacent line where indicated. The first two controls keep the same calls. The last case deliberately requests an unnecessary following line. Small variations come from random reference IDs.

### Retrieval strategies with identical tool definitions

Both sides here use identical tool definitions. Negative changes mean fewer total tokens. We appended 4,096 single-token words to the longer prompts, repeated at every turn.

| Evidence | Model calls | Short prompt | Longer prompt |
| --- | ---: | ---: | ---: |
| Following line | 3 → 3 | −50.5% | −11.7% |
| Preceding line | 4 → 3 | −60.1% | −32.7% |
| Three preceding lines at separate matches | 4 → 3 | −78.1% | −43.6% |
| Extra line at eight matches | 3 → 3 | +11.4% | +1.7% |

In the following-line case, we placed the code beyond the default 96-unit excerpt. The original strategy used `read_tool_result` with a literal query, returning up to 2,048 tokens. For preceding lines it used grep followed by reads starting 256 UTF-16 units before each hit. All three reads in the multiple-match case were requested in one model turn. The shorter excerpt helped even when the number of calls stayed the same.

We used the default 8,192-token threshold and 128-token preview. The log tool returned a serialized string with escaped newlines, about 151 KB for 1,800 events or 799 bytes for the nine-line inline control. The local HTTP endpoint followed a fixed strategy. CL100K_BASE estimates cover serialized messages, tool definitions and assistant responses at every turn. No remote model chose the tools. These measurements do not establish provider charges, cache behavior, accuracy on real tasks or end-to-end response time.

### Local retrieval time

Median milliseconds per retrieval sequence, including all requested reads. Each cell compares the original strategy and implementation with the last column above. The source result was already stored. Each backend reused one reader across warm-up and measurement. Follow-up reads ran sequentially, including parsing the grep result and preparing read arguments. The timer excludes writes, model calls and HTTP transport.

| Evidence | Files, ms | PostgreSQL, ms |
| --- | ---: | ---: |
| Code at match | 0.173 → 0.164 | 0.618 → 0.458 |
| Following line | 0.229 → 0.169 | 0.682 → 0.468 |
| Preceding line | 0.344 → 0.169 | 1.186 → 0.468 |
| Three separate matches | 0.710 → 0.183 | 2.390 → 0.503 |
| Unnecessary context at eight matches | 0.190 → 0.219 | 0.690 → 0.579 |

We measured 16,000 sequences in four JVMs in original, new, new, original order. Each JVM used 30 warm-up rounds and 40 measured rounds per backend, with ten seeds for each of five cases in shuffled order. Each median covers 800 sequences. PostgreSQL used uncompressed ASCII data and native search on the same host. Small differences were sensitive to warm-up. The clearest benefit came from avoiding additional reads.

## PostgreSQL literal search

We replayed the [2,000-line BGL log](https://github.com/logpai/loghub/blob/master/BGL/BGL_2k.log) through a Spring AI `ChatClient`. A scripted model requested the log, searched for a timestamp on line 1,522 and read the matching page. Each call stored 321,150 bytes, produced the expected record and executed the original tool once. No inference or MCP transport was timed.

### Concurrent context search and read

We measured **23,040 calls** on three fresh local PostgreSQL 17.12 databases. Each call saved the BGL log, requested `before: 1` and read a longer passage from `contentOffset`. Both implementations returned the expected record. The initial context implementation (`d7611ab`) had to locate the start of the excerpt again. Direct seeking (`c09d6b9`) reuses the verified ASCII mapping and avoids starting a separate Spring transaction for a standalone read. Connection checkouts fell from four to three per call. This comparison measures the combined changes.

| Clients | Read path | Calls/s | p50 ms | p95 ms | p99 ms | Mean save ms | Mean grep ms | Mean read ms | Mean pool wait ms |
| ---: | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 8 | Rescan | 278.04 | 22.59 | 47.66 | 111.50 | 17.51 | 3.60 | 6.33 | 0.06 |
| 8 | Direct | 330.78 | 18.98 | 44.97 | 133.62 | 18.24 | 2.63 | 2.44 | 0.01 |
| 24 | Rescan | 304.00 | 65.40 | 135.78 | 198.68 | 37.53 | 12.61 | 22.50 | 36.35 |
| 24 | Direct | 355.96 | 54.44 | 119.68 | 203.43 | 39.83 | 11.72 | 10.15 | 30.82 |

Direct seeking improved throughput in 20 of 24 paired rounds at eight clients (+19.0%) and 21 of 24 at 24 clients (+17.1%). **Tail latency remained variable.** The pooled p99 rose 19.8% and 2.4% respectively. The save phase took longest in all 58 slowest direct calls at eight clients and 46 of 58 at 24. This phase includes the source tool, serialization, pool acquisition and commit. At 24 clients, the ten-connection pool still accounted for 30.82 ms of the average 61.71 ms call. Do not add pool wait to the other phases.

We sampled active PostgreSQL sessions every 50 ms across both paths, including warm-up. The most frequent waits were `Lock/extend` (growing a relation) and `LWLock/WALWrite` (writing the transaction log). The databases reported zero deadlocks. Sampling can miss short waits. No cleanup ran during this test. Plans on each database with 8,640 rows used the primary key for a range read and the expiry index for an ordered selection with no expired rows. Test deletion contention separately when [configuring cleanup](postgresql.md#manage-expiry-and-cleanup).

Each database ran two Java 21 processes in alternating order with four active processors and a ten-connection HikariCP pool each. Each process warmed up with 240 calls per concurrency, then ran eight rounds of 240 calls per concurrency, alternating client order. Each table row pools 5,760 calls. Throughput divides calls by total batch time. Percentiles use nearest ranks. We used `EXTERNAL` storage and `max_wal_size=4GB` with `fsync`, `synchronous_commit` and `full_page_writes` enabled. The workload covers one late ASCII hit on the same host. It cannot predict throughput on a different disk or network.

### Isolating the native search setting

In a separate experiment before line context was added, we ran 11,520 calls with the same application in two Java 21 processes, changing only `spring.ai.tool-result-store.jdbc.native-search`. Each process used four active processors and a ten-connection HikariCP pool. The local PostgreSQL 17.12 server used `EXTERNAL` storage and `max_wal_size=4GB`. We kept `fsync`, `synchronous_commit` and `full_page_writes` enabled.

Each process warmed up with 240 calls at each concurrency. We then alternated process order and client count order for twelve rounds of 240 calls per combination. Each row covers 2,880 successful calls. Each call acquired a connection three times with native search enabled and four times with streaming.

Throughput divides calls by total batch time. Percentiles use nearest ranks on complete client calls. Phase timings include the Spring AI loop. Pool waits are already included in the phases.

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

We ran the five manifest scenarios below with a 4,096-token threshold, 128-token preview and 2,048-token page. A scripted Spring AI model used each of three paths for three seeds on files and PostgreSQL 17.12. The paths were storage disabled, a literal read, and a grep. The six-row manifest stayed inline in every case. The receipt task required a second business tool using the tracking code from the manifest.

All 90 calls returned the expected code. Each called the manifest tool once. The 48 stored results took one retrieval each. These checks cover the data path. They do not measure a remote model’s tool choice, token usage, cost or latency.

## Agent benchmark with and without storage

We ran **168 tasks** (467 model calls) through Spring AI `ChatClient.call()` with PostgreSQL 17 and four OpenAI models. The agent chose which tools to call and in what order. A tracking task asked for an eight-character code from a delivery manifest. The receipt task required using that code with a second business tool. The target row was between 50% and 62.5% of the way through each synthetic manifest. The four sizes averaged 506, 23,330, 330,628 and 1,059,273 serialized bytes.

- **Off** disables the advisor and sends the full result.
- **512-token preview** uses a 4,096-token threshold and 2,048-token pages.
- **Compact** keeps the threshold and sets `preview-tokens=128` and `page-tokens=256`. We skipped Compact for the small manifest because it stays inline. The [storage checks](#offload-thresholds-and-page-size) explain why the additional tool definitions still cost tokens.

Both remote configurations stored the 300-row manifest. The [current 8,192-token threshold](#when-does-retrieval-save-tokens) keeps it inline and combines a 128-token preview with 2,048-token pages for larger results. The [scripted comparison](#choosing-a-retrieval-strategy) isolates the effect of preview size.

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

### Why stored lookups cost about the same

In Compact mode all 36 tracking lookups on stored manifests used three model calls each. At every size, six tasks used grep and six used read. Each model saw only a reference, a short preview and a bounded retrieval result from the manifest.

The table breaks down API charges in USD per 1,000 tracking tasks. For these Compact calls the provider reported zero cache reads and writes. The calculation uses each model's own rates before averaging. We show four decimals here to explain rounding in the README.

| Rows | Input | Output | Total |
| ---: | ---: | ---: | ---: |
| 300 | 4.8162 | 0.9843 | 5.8005 |
| 4,260 | 4.8196 | 0.9930 | 5.8127 |
| 13,650 | 4.8206 | 0.9683 | 5.7889 |

At 13,650 rows the mean input rose from 1,663.2 to 1,666.4 tokens compared with 300 rows, while output fell from 71.7 to 70.9. The drop in output charges outweighed the small increase in input charges. The difference is about one cent per thousand tasks in this sample. It gives no reason to expect a larger input to cost less.

The 300-row receipt task is a different workload. It required another business tool and a fourth model call, bringing mean usage to 2,497 tokens and projected cost to USD 8.10 per 1,000 tasks.

### How often was storage faster?

Each pair uses the same model, task and synthetic manifest. The counts below compare elapsed time with storage enabled against sending the full result. The columns count faster attempts out of twelve. Unsuccessful answers remain in the comparison. The six-row result stayed inline, so we skipped the Compact variant.

| Task | 512-token preview | Compact |
| --- | ---: | ---: |
| Tracking · 6 rows | 3/12 | — |
| Tracking · 300 rows | 1/12 | 1/12 |
| Receipt · 300 rows | 0/12 | 0/12 |
| Tracking · 4,260 rows | 3/12 | 3/12 |
| Tracking · 13,650 rows | 8/12 | 8/12 |

The larger input did not improve latency for every model. On the 1 MiB lookup, the following times are means of three attempts per model. The last column counts pairs in which Compact finished sooner.

| Model | Full result | Compact | Faster |
| --- | ---: | ---: | ---: |
| Luna | 5.19 s | 2.22 s | 3/3 |
| Terra | 4.64 s | 3.98 s | 2/3 |
| Sol | 2.62 s | 5.52 s | 0/3 |
| Astra | 7.67 s | 5.21 s | 3/3 |

These samples cover targeted lookups. The four measured sizes do not establish a general break-even point. A task that needs the entire document may require several retrieval calls.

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

## Offload thresholds and page size

### When does retrieval save tokens?

The threshold measurements used the original read and grep descriptions, before line context was added. An extra model call repeats the prompt, tool definitions and history. A single grep usually returns less text than a read starting at the same match. The longer the repeated context, the larger a result needs to be for either tool to save tokens.

We compared storage with **keeping the result inline while the starter is enabled**. Each cell below gives the **first tested mean result size** at which retrieval used fewer total tokens per task. The values in parentheses mark the first tested size with at least **25% savings**. This second measure distinguishes a small gain from a substantial one. Both numbers refer to estimated tokens in the original tool result.

| Task and extra prompt tokens | Grep | Read at match |
| --- | ---: | ---: |
| Tracking, short prompt | 1,063 (1,900) | ≤2,115 (4,094) |
| Tracking, +4,096 | 5,057 (9,679) | 6,737 (12,622) |
| Tracking, +8,192 | 9,050 (21,025) | 10,718 (21,025) |
| Receipt, short prompt | 644 (1,163) | ≤2,115 (2,534) |

These are sampled points. With 4,096 extra tokens, the crossover fell between 4,841 and 5,057 for grep and between 6,516 and 6,737 for read. We only tested read on results larger than a full 2,048-token page. It already saved tokens at the smallest eligible size for both short prompts. The receipt task benefited earlier because the inline manifest would have been sent again to complete the second business tool call.

**What if the starter is disabled?** For a short tracking prompt, the first savings against that baseline came at 1,692 tokens for grep and 2,955 for read. With 4,096 extra tokens they came at 5,692 and 7,356. Disabling storage removes both retrieval schemas, saving 682 estimated input tokens over the two inline calls in this simulation.

### Choosing a threshold

We tested 4,096, 8,192 and 16,384 tokens per result on the same short tracking prompt. Each column shows **mean total tokens per task** over ten manifests. When a result exceeded the threshold the script used one grep, adding a third model call.

| Rows | 4,096 | 8,192 | 16,384 |
| ---: | ---: | ---: | ---: |
| 160 | 2,186 | 5,532 | 5,532 |
| 300 | 2,184 | 9,350 | 9,350 |
| 320 | 2,185 | 2,188 | 9,891 |
| 600 | 2,186 | 2,187 | 17,534 |
| 800 | 2,188 | 2,187 | 2,188 |

- **4,096** favors short, targeted lookups. At 300 rows it saved about 77% of the tokens relative to 8,192. The [remote Compact test](#agent-benchmark-with-and-without-storage) also showed the latency risk of another model call at that size.
- **8,192** keeps medium responses inline and covers the observed crossover for both tools with 4,096 extra prompt tokens. At 320 rows with that context, one grep saved 20% and one read saved 10% relative to inline. With 8,192 extra prompt tokens the same operations **increased** usage by 1.9% and 8.7%.
- **16,384** can avoid an extra round trip on long conversations. At 600 rows with a short prompt it used about eight times as many tokens as 8,192. Check your prompt length, tool mix and how often the model needs multiple pages before raising the limit.

The default batch budget of 16,384 accommodates two full-size results. We tested the boundaries separately. The single-result experiment cannot identify the best batch limit or a latency crossover.

<details>
<summary>Local experiment and counting method</summary>

We ran **11,310 scripted tasks** through Spring AI `ChatClient` with local files, a loopback HTTP endpoint and no remote inference. All tasks returned the expected code and executed the manifest tool once. The endpoint received 30,682 requests. We used 72 manifest sizes from 6 to 800 rows and ten synthetic manifests per size. Each ticket appeared between 50% and 62.5% of the way through the manifest. The extended prompts appended 4,096 or 8,192 repetitions of the single-token string `" context"` to isolate the effect of repeated input.

For each size and task we disabled the advisor, kept both retrieval tools registered with a 65,536-token inline limit, or forced storage and queried the ticket. We used a 128-token preview and a 2,048-token threshold and page for the forced queries. For results of at most 2,048 tokens we forced grep with a 128-token threshold and page. The matching line still fit. We separately exercised the three candidate thresholds on 13 sizes with a short tracking prompt. Each candidate had a batch budget twice its result budget.

We counted CL100K_BASE tokens in the serialized tool text to decide when to store it. For task totals we summed estimates for the compact JSON of `messages` and `tools` on every request and each scripted assistant message, including tool call arguments and the final answer. These estimates include repeated history. Random reference IDs slightly affect counts. Provider formatting, reasoning tokens, cache prices, network time and inference are outside this experiment. Use the [remote trials](#agent-benchmark-with-and-without-storage) for provider usage and timings at their tested settings.

</details>

### What gets stored?

With the [current defaults](../README.md#why-these-defaults), none of the ten 310-row results exceeded the individual budget. Four of ten crossed it at 311 rows, seven at 312 and all ten at 320. The processor counts tokens, so row length and JSON escaping matter.

We also checked exact boundaries with repeated single-token strings and a counting store. Each case ran three times. The batch examples use results that each fit individually.

| Input in estimated tokens | Total | Writes |
| --- | ---: | ---: |
| 8,191 or 8,192 | ≤8,192 | 0 |
| 8,193 | 8,193 | 1 |
| 6,000 + 6,000 + 4,383 | 16,383 | 0 |
| 6,000 + 6,000 + 4,384 | 16,384 | 0 |
| 6,000 + 6,000 + 4,385 | 16,385 | 1 |
| 6,000 + 6,000 + 6,000 | 18,000 | 1 |

### How much tool text reaches the model?

We separately ran `ToolResultProcessor` with `ToolResultLimits.defaults()` and an in-memory store. We verified that inline results reached the model unchanged. For stored results, we checked the original text was saved exactly once and that `grep_tool_result` returned the requested code.

Each row averages three manifests. The values are CL100K_BASE estimates for the original text, the first response (inline text or preview) and one grep response where needed. Totals use unrounded means. Random UUIDs can change the preview count slightly.

| Rows | Original | First response | Grep | Total sent |
| ---: | ---: | ---: | ---: | ---: |
| 6 | 166 | 166 | — | 166 |
| 300 | 7,903 | 7,903 | — | 7,903 |
| 320 | 8,420 | 127 | 44 | 171 |
| 4,260 | 111,931 | 124 | 45 | 169 |
| 13,650 | 358,600 | 127 | 53 | 180 |

This counts each tool response once. The task totals above also include prompts, tool definitions, repeated messages and assistant output.

### How much fits in a page?

We read from offset zero through the first 50 rows of each saved 320-row manifest, including the header. Each call followed the previous `nextOffset`. We stopped once the start of row 51 was reached or passed. We verified each page against the original text and checked its serialized token count.

| Manifest | Target tokens | 256-token pages | 2,048-token pages |
| --- | ---: | ---: | ---: |
| 1 | 1,310 | 7 reads | 1 read |
| 2 | 1,320 | 7 reads | 1 read |
| 3 | 1,310 | 7 reads | 1 read |

The page budget includes escaped content, the offset and continuation metadata. The number of reads measures tool calls only. No provider requests were made in this check. For a single tracking code, one grep excerpt already contained the answer.

## Choosing a retrieval strategy

If the source supports filtering by ticket, use it to avoid sending or storing the whole document. Otherwise, try a short preview and a literal query. Use `read_tool_result` with a query for a passage around the first match. Use `grep_tool_result` for several short matches.

**Preview size alone.** We replayed 80 Spring AI tasks with PostgreSQL 17 and a scripted model. Each cell averages the same ten 300-row manifests with a 4,096-token threshold. Only the preview size changed. Pages stayed at 2,048 tokens. All 80 tasks returned the expected code.

| Retrieval tool | Task | Previous preview (512) | Current preview (128) | Change |
| --- | --- | ---: | ---: | ---: |
| Grep | Tracking | 2,787 | 2,072 | −25.65% |
| Grep | Receipt | 4,050 | 2,980 | −26.42% |
| Read at first match | Tracking | 4,586 | 3,875 | −15.52% |
| Read at first match | Receipt | 7,649 | 6,581 | −13.96% |

Both scripted comparisons estimate cumulative input tokens with CL100K_BASE on the compact JSON containing the actual `messages` and `tools` sent to a local test endpoint. Provider chat formatting, generated output, inference time and cache discounts are excluded.

<details>
<summary>Page size and filtering at the source</summary>

This separate control used 180 scripted tasks with a 4,096-token threshold when storage was enabled. Each cell averages ten successful tasks.

| Strategy | Tracking, 6 rows | Tracking, 300 rows | Receipt, 300 rows |
| --- | ---: | ---: | ---: |
| Full result, store disabled | 603 | 8,623 | 17,126 |
| 512-token preview, grep snippet | 1,285 | 2,787 | 4,049 |
| 128-token preview, grep snippet | 1,285 | 2,073 | 2,976 |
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

## PostgreSQL under load

### Pool size at 8 to 200 clients

We replayed **24,000 calls** against local PostgreSQL 17.12. Each request used HikariCP to save a 321,150-byte BGL log, found a late timestamp using native search with `before: 1` and read from `contentOffset`. Each call returned the expected page, executed the source once and acquired a connection three times. No model inference, remote network or expiry sweeps were included.

| Clients | Connections | Calls/s | Median ms | p95 ms | p99 ms | Mean pool wait ms |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 8 | 10 | 263.36 | 19.37 | 69.78 | 183.11 | 0.03 |
| 8 | 4 | 256.40 | 21.58 | 79.64 | 211.52 | 11.60 |
| 24 | 10 | 385.99 | 52.46 | 116.28 | 159.97 | 29.48 |
| 24 | 4 | 312.86 | 58.74 | 163.64 | 370.11 | 56.33 |
| 50 | 10 | 302.38 | 104.29 | 341.89 | 1527.58 | 116.18 |
| 50 | 4 | 271.81 | 140.51 | 385.12 | 553.13 | 145.56 |
| 100 | 10 | 344.35 | 189.26 | 650.00 | 936.40 | 202.94 |
| 100 | 4 | 276.72 | 243.92 | 847.32 | 1058.28 | 290.60 |
| 200 | 10 | 322.77 | 388.27 | 1154.79 | 1349.88 | 422.74 |
| 200 | 4 | 276.37 | 488.34 | 1105.94 | 1363.56 | 524.52 |

Both processes ran the same code. Each used four active processors, a 512 MiB initial heap and a 1.5 GiB maximum. After 400 warm-up calls per configuration, six rounds of 400 calls per configuration alternated pool order and client order. Throughput divides 2,400 calls by total batch time. Percentiles use nearest ranks. Pool wait sums connection acquisition time per call and is already included in the latency. The database used `EXTERNAL` storage and `max_wal_size=4GB` with durability enabled.

Ten connections had higher aggregate throughput at every client count, with substantial variation between rounds. At 50 clients the ten-connection pool had a worse p99. At 200 clients, it spent 422.74 ms of the average 458.59 ms acquiring connections. PostgreSQL reported zero deadlocks. The most frequent sampled waits were relation extension and WAL writes. JDK Flight Recorder reported maximum GC pauses of 57.83 ms with ten connections and 65.24 ms with four, including warm-up. These samples do not establish an optimal pool size. Load-test with the actual disk and network before sizing a deployment.

### Streaming and storage controls

Slow writes can occupy the whole pool and delay reads. In a separate streaming test, one batch fell to 31.0 calls/s during a checkpoint whose slowest file sync took 5.04 s. One sample showed the checkpointer in `DataFileSync`, nine connections waiting on `WALWrite` and one on `WalInitSync`. Write-ahead log waits also occurred outside checkpoints. A short benchmark can miss these stalls.

**JDBC control.** A separate JDBC client ran four transactions per request (insert, two slices and a page read) with precomputed payload and offset, skipping tokenization, scanning and Spring AI. With 4,320 measured calls per case it reached 264.0 calls/s at 8 clients and 357.6 at 24. Raising `max_wal_size` to 4 GB gave 333.9 at 24. These separate runs show that PostgreSQL can serve 24 clients here. They cannot isolate framework overhead or establish an optimal WAL size.

**Pool and compression.** Each row represents one short run of 2,400 measured calls with 24 clients, streaming search and `max_wal_size=4GB`. Checkout time is the average across calls, adding up the four checkouts in each call.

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

For a 2,490,397-byte multilingual JSON file with 32,768 orders, a late scalar JSON Pointer took **7.76 → 3.51 ms**. A distant raw read took **7.07 → 5.93 ms** on a fresh reader. After a previous seek to the last order, jumps within the last quarter took **5.94 → 0.54 ms**, fetching a median of **2,269,106 → 24,576 bytes**. These are medians of 21 reads after 10 warm-ups, with 256-token pages. Response hashes matched across versions. These measurements predate the reuse of JSON Pointer positions for repeated lookups.

## Remote model and MCP

We tested Spring AI 2.1.0 with `koboldcpp/gemma-4-E4B-it` via AI Horde and a local MCP server over standard I/O. Only synthetic data went to the public model. The prompt specified the tool sequence. The model had to locate the second match and return a random eight-character receipt hidden from both the preview and the search snippets.

The optimized PostgreSQL run delivered **1,004 estimated tokens** across the preview (490), grep (79) and read (435), compared with **10,560** for the original result using CL100K_BASE. That is **90.5% less tool text** at the final turn. The test capped each result at 512 tokens. This comparison excludes prompts, tool schemas, repeated history and provider billing.

| Store and client mode | Correct receipt | Model turns per run | MCP invocations per run | Wall time before → after |
| --- | --- | ---: | ---: | ---: |
| PostgreSQL, `call()` | Yes | 4 | 1 | 81.6 s → 152.1 s |
| Local files, `stream()` | Yes | 4 | 1 | 151.8 s → 98.4 s |

An earlier local `call()` attempt stopped after grep with a provider HTTP 503. Each test allowed up to two SDK retries per model request and used a fresh receipt. Durations include public queue time. Use these individual runs to check compatibility only.
