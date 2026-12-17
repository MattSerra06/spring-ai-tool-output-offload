# Counting long tool results

A 2.6-million-letter string exhausted a 128 MiB Java heap when counted in one call.
Counting the same string in windows of 32,768 UTF-16 units finished on that heap.
Each window ends at a Unicode code point boundary. The original string still lives in
memory and is stored unchanged.

Only Spring AI’s `JTokkitTokenCountEstimator` uses windows. Its subclasses and other
estimators receive the whole input, since their estimates may depend on the complete
string. Short inputs, including ordinary previews and pages, follow the original path.
If a reserved token literal causes JTokkit to reject a window, the counter splits
the offending span between `<` and `|` before retrying.

## Stopping once a result exceeds the limit

For an ordinary tool result, the processor stops at the first complete window
where the running estimate exceeds `max-result-tokens`. If the count equals the
limit, counting continues. This keeps long but inexpensive results eligible for
the original response. For example, with a limit of 4,096 tokens, the input
`" x".repeat(100_000)` already contributes 16,384 tokens in its first 32,768
UTF-16 units with CL100K_BASE. The processor can store the complete result
without counting the remaining 167,232 units.

When there is room for a preview, a partial count appears as
`"estimatedTokensAtLeast": 16384, "countedChars": 32768`. The first value is a
lower bound on the **windowed estimate**. The second gives the prefix length in
UTF-16 units, which accounts for any adjustment at a surrogate pair. A complete
count uses `estimatedTokens`. A compact reference can omit all three fields.

The processor replaces every result with a partial count before allocating the
remaining batch budget. It measures the complete JSON for previews, references,
read pages and grep responses. Custom estimators still receive the full input.

Within a batch, the built-in estimator can reuse the previous action’s count
for identical text. A partial count can also apply to a different result with
the same counted prefix and matching Unicode boundary. The processor compares
at most two more UTF-16 units beyond that prefix. Each result still counts
toward the batch budget. Saved results get separate keys and a preview when
space permits. Reuse saves tokenizer work without reducing the model’s input.

## Measurements for complete counts

One fresh Linux JVM per case, Amazon Corretto 21.0.13.1, Serial GC, 64 MiB initial heap,
768 MiB maximum heap, Spring AI Commons 2.1.0, JTokkit 1.1.0, CL100K_BASE.
Each input repeats the listed fragment 100,000 times.

| Fragment | Whole tokens | Windowed tokens | Difference | Whole peak RSS | Windowed peak RSS |
| --- | ---: | ---: | ---: | ---: | ---: |
| `abcdefghijklmnopqrstuvwxyz` | 100,000 | 100,249 | +0.249% | 636,264 KiB | 122,644 KiB |
| 26 lowercase `a` letters | 325,000 | 325,000 | 0% | 673,372 KiB | 126,480 KiB |
| `東京é🚀 & hello` | 900,000 | 900,024 | +0.0027% | 88,884 KiB | 102,368 KiB |

Peak RSS is the Linux process high-water mark, including the JVM, input and vocabulary.
The memory benefit was largest for unbroken letters. The mixed sample used slightly
more memory with windows. Running the alphabet case again with `-Xmx128m` produced
`OutOfMemoryError` in JTokkit’s `TokenEncoderLarge` for the whole input. The windowed
count returned 100,249 with 124,656 KiB peak RSS.

Tokenization can merge characters across a window boundary. Differences can depend
on the text and encoding, so the measured percentages cannot bound the error on other inputs.
The limits apply to estimates.

## Reproduce

From the repository root on Linux, first run `./mvnw -pl spring-ai-tool-result-store compile`
to populate the default Maven cache. Then run the following in a UTF-8 shell with JDK 21.

```sh
out=$(mktemp -d)
cat > "$out/Profile.java" <<'JAVA'
package io.github.mattserra06.ai.toolresult;

import java.nio.file.Files;
import java.nio.file.Path;
import org.springframework.ai.tokenizer.JTokkitTokenCountEstimator;

public class Profile {
    public static void main(String[] args) throws Exception {
        var estimator = new JTokkitTokenCountEstimator();
        var counter = new ToolResultTokenCounter(estimator);
        String input = args[1].repeat(100_000);
        estimator.estimate("Warm up");
        System.gc();
        long start = System.nanoTime();
        int tokens = args[0].equals("whole") ? estimator.estimate(input) : counter.count(input);
        System.out.println("tokens=" + tokens + " ms=" + (System.nanoTime() - start) / 1_000_000);
        Files.readAllLines(Path.of("/proc/self/status")).stream()
            .filter(s -> s.startsWith("VmHWM")).forEach(System.out::println);
    }
}
JAVA

repo="$HOME/.m2/repository"
cp="$out:spring-ai-tool-result-store/target/classes"
cp="$cp:$repo/org/springframework/ai/spring-ai-commons/2.1.0/spring-ai-commons-2.1.0.jar"
cp="$cp:$repo/com/knuddels/jtokkit/1.1.0/jtokkit-1.1.0.jar"
javac -cp "$cp" -d "$out" "$out/Profile.java"
for input in abcdefghijklmnopqrstuvwxyz aaaaaaaaaaaaaaaaaaaaaaaaaa '東京é🚀 & hello'; do
    for mode in whole window; do
        echo "$input $mode"
        java -Xms64m -Xmx768m -XX:+UseSerialGC -cp "$cp" \
            io.github.mattserra06.ai.toolresult.Profile "$mode" "$input"
    done
done
```

To check the low-memory case, use `-Xmx128m` and only the alphabet fragment.
